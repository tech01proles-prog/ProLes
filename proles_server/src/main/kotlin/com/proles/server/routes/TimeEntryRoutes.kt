package com.proles.server.routes

import com.proles.server.config.PermissionMiddleware
import com.proles.server.config.PermissionMiddleware.checkPermission
import com.proles.server.data.TimeEntriesTable
import com.proles.server.data.BusinessTripsTable
import com.proles.server.model.Permission
import com.proles.server.model.TimeEntry
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.datetime.LocalDate as KtLocalDate
import org.jetbrains.exposed.sql.Op
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greaterEq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.lessEq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import java.time.LocalDate as JavaLocalDate
import java.util.UUID

private fun normalizeWorkCountry(value: String): String {
    val normalized = value.trim().uppercase()
    return when {
        normalized in setOf("BY", "RB", "РБ") || normalized.contains("БЕЛАР") || normalized.contains("BELARUS") -> "BY"
        normalized in setOf("RF", "RU", "РФ") || normalized.contains("РОСС") || normalized.contains("RUSSIA") -> "RF"
        normalized == "KZ" || normalized.contains("КАЗАХ") || normalized.contains("KAZAKH") -> "KZ"
        normalized == "CN" || normalized.contains("КИТА") || normalized.contains("CHINA") -> "CN"
        else -> value.trim().take(100).ifBlank { "BY" }
    }
}

/**
 * New time entries use the trip destination for dates covered by a business trip.
 * Existing time entries are never rewritten when a trip is closed or edited.
 */
private fun resolveWorkCountry(userId: UUID, workDate: KtLocalDate): String {
    val userIdText = userId.toString()
    val matchingTrip = BusinessTripsTable.selectAll()
        .toList()
        .filter { trip ->
            val tripUserId = trip[BusinessTripsTable.userId].value
            val participants = trip[BusinessTripsTable.participants]
            val belongsToUser = tripUserId == userId || participants.contains(userIdText)
            val isCancelled = trip[BusinessTripsTable.status].equals("CANCELLED", ignoreCase = true)
            val tripStart = trip[BusinessTripsTable.startDate] ?: trip[BusinessTripsTable.date]
            val tripEnd = trip[BusinessTripsTable.endDate] ?: trip[BusinessTripsTable.completedDate]
            belongsToUser && !isCancelled && workDate >= tripStart && (tripEnd == null || workDate <= tripEnd)
        }
        .maxByOrNull { trip -> trip[BusinessTripsTable.startDate] ?: trip[BusinessTripsTable.date] }

    return matchingTrip?.let { normalizeWorkCountry(it[BusinessTripsTable.country]) } ?: "BY"
}

internal fun Route.timeEntryRoutes() {
    route("/api/v1/entries") {
        get("/all") {
            val session = call.requireSession() ?: return@get
            if (!PermissionMiddleware.canView(session.userId, Permission.TIMESHEET_ALL)) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }

            val dateFromText =
                call.request.queryParameters["dateFrom"]
            val dateToText =
                call.request.queryParameters["dateTo"]

            val dateFrom = dateFromText
                ?.takeIf(String::isNotBlank)
                ?.let {
                    runCatching { KtLocalDate.parse(it) }
                        .getOrNull()
                        ?: return@get call.respond(
                            HttpStatusCode.BadRequest,
                            "Invalid dateFrom"
                        )
                }

            val dateTo = dateToText
                ?.takeIf(String::isNotBlank)
                ?.let {
                    runCatching { KtLocalDate.parse(it) }
                        .getOrNull()
                        ?: return@get call.respond(
                            HttpStatusCode.BadRequest,
                            "Invalid dateTo"
                        )
                }

            val entries = transaction {
                var condition: Op<Boolean> =
                    TimeEntriesTable.id neq UUID(0L, 0L)

                dateFrom?.let {
                    condition = condition and
                        (TimeEntriesTable.date greaterEq it)
                }

                dateTo?.let {
                    condition = condition and
                        (TimeEntriesTable.date lessEq it)
                }

                TimeEntriesTable
                    .selectAll()
                    .where { condition }
                    .orderBy(
                        TimeEntriesTable.date to SortOrder.DESC
                    )
                    .map(::mapTimeEntry)
            }

            call.respond(HttpStatusCode.OK, entries)
        }

        get {
            val session = call.requireSession() ?: return@get

            val userId = call.request.queryParameters["userId"]
                .toRouteUuidOrNull()
                ?: return@get call.respond(
                    HttpStatusCode.BadRequest,
                    "Valid userId required"
                )

            if (
                userId != session.userId && !PermissionMiddleware.canView(session.userId, Permission.TIMESHEET_ALL)
            ) {
                return@get call.respond(
                    HttpStatusCode.Forbidden,
                    "Access denied"
                )
            }

            val dateFromText =
                call.request.queryParameters["dateFrom"]
            val dateToText =
                call.request.queryParameters["dateTo"]

            val dateFrom = dateFromText
                ?.takeIf(String::isNotBlank)
                ?.let {
                    runCatching { KtLocalDate.parse(it) }
                        .getOrNull()
                        ?: return@get call.respond(
                            HttpStatusCode.BadRequest,
                            "Invalid dateFrom"
                        )
                }

            val dateTo = dateToText
                ?.takeIf(String::isNotBlank)
                ?.let {
                    runCatching { KtLocalDate.parse(it) }
                        .getOrNull()
                        ?: return@get call.respond(
                            HttpStatusCode.BadRequest,
                            "Invalid dateTo"
                        )
                }

            val entries = transaction {
                var condition: Op<Boolean> =
                    TimeEntriesTable.userId eq userId

                dateFrom?.let {
                    condition = condition and
                        (TimeEntriesTable.date greaterEq it)
                }

                dateTo?.let {
                    condition = condition and
                        (TimeEntriesTable.date lessEq it)
                }

                TimeEntriesTable
                    .selectAll()
                    .where { condition }
                    .orderBy(
                        TimeEntriesTable.date to SortOrder.DESC
                    )
                    .map(::mapTimeEntry)
            }

            call.respond(HttpStatusCode.OK, entries)
        }

        post {
            val session = call.requireSession() ?: return@post

            val entry = try {
                call.receive<TimeEntry>()
            } catch (e: Exception) {
                return@post call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid JSON: ${e.message}"
                )
            }

            val entryId =
                entry.id.toRouteUuidOrNull() ?: UUID.randomUUID()
            val userId = entry.userId.toRouteUuidOrNull()
                ?: return@post call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid userId"
                )
            val projectId = entry.projectId.toRouteUuidOrNull()
                ?: return@post call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid projectId"
                )
            val subprojectId =
                entry.subprojectId.toRouteUuidOrNull()
            val entryDate = runCatching {
                KtLocalDate.parse(entry.date)
            }.getOrElse {
                return@post call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid date"
                )
            }

            if (entry.hours <= 0f) {
                return@post call.respond(
                    HttpStatusCode.BadRequest,
                    "Hours must be greater than zero"
                )
            }

            if (
                userId != session.userId && !PermissionMiddleware.canCreate(session.userId, Permission.TIMESHEET_ALL)
            ) {
                return@post call.respond(
                    HttpStatusCode.Forbidden,
                    "Access denied"
                )
            }

            val created = try {
                transaction {
                    if (
                        !validateActiveSubproject(
                            projectId,
                            subprojectId
                        )
                    ) {
                        throw IllegalArgumentException(
                            "Подпроект не принадлежит проекту " +
                                "или архивирован"
                        )
                    }

                    TimeEntriesTable.insert {
                        it[id] = entryId
                        it[TimeEntriesTable.userId] = userId
                        it[TimeEntriesTable.projectId] = projectId
                        it[
                            TimeEntriesTable.subprojectId
                        ] = subprojectId
                        it[projectName] = entry.projectName
                        it[date] = entryDate
                        it[hours] = entry.hours
                        it[workType] = entry.workType?.takeIf { value -> value in setOf("SHOREMONTAGE", "PRODUCTION") }
                        it[isRoad] = entry.isRoad
                        it[country] = resolveWorkCountry(userId, entryDate)
                        it[comment] = entry.comment
                        it[synced] = entry.synced
                    }

                    TimeEntriesTable
                        .selectAll()
                        .where {
                            TimeEntriesTable.id eq entryId
                        }
                        .single()
                        .let(::mapTimeEntry)
                }
            } catch (e: IllegalArgumentException) {
                return@post call.respond(
                    HttpStatusCode.BadRequest,
                    e.message ?: "Invalid subproject"
                )
            }

            call.respond(HttpStatusCode.Created, created)
        }

        put {
            val session = call.requireSession() ?: return@put

            val entry = try {
                call.receive<TimeEntry>()
            } catch (e: Exception) {
                return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid JSON: ${e.message}"
                )
            }

            val entryId =
                entry.id.toRouteUuidOrNull() ?: UUID.randomUUID()
            val userId = entry.userId.toRouteUuidOrNull()
                ?: return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid userId"
                )
            val projectId = entry.projectId.toRouteUuidOrNull()
                ?: return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid projectId"
                )
            val subprojectId =
                entry.subprojectId.toRouteUuidOrNull()
            val entryDate = runCatching {
                KtLocalDate.parse(entry.date)
            }.getOrElse {
                return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid date"
                )
            }

            val javaEntryDate = JavaLocalDate.of(
                entryDate.year,
                entryDate.monthNumber,
                entryDate.dayOfMonth
            )

            if (javaEntryDate > JavaLocalDate.now()) {
                return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "Нельзя добавлять часы за будущие даты"
                )
            }

            if (entry.hours <= 0f) {
                return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "Hours must be greater than zero"
                )
            }

            val result = try {
                transaction {
                    if (
                        !validateActiveSubproject(
                            projectId,
                            subprojectId
                        )
                    ) {
                        throw IllegalArgumentException(
                            "Подпроект не принадлежит проекту " +
                                "или архивирован"
                        )
                    }

                                        val existing = TimeEntriesTable
                        .selectAll()
                        .where {
                            TimeEntriesTable.id eq entryId
                        }
                        .singleOrNull()

                    if (existing != null) {
                        val existingUserId = existing[TimeEntriesTable.userId].value
                        if (
                            existingUserId != session.userId &&
                            !PermissionMiddleware.canEdit(session.userId, Permission.TIMESHEET_ALL)
                        ) {
                            throw SecurityException("Access denied")
                        }
                        if (userId != existingUserId) {
                            throw IllegalArgumentException(
                                "Нельзя менять сотрудника в существующей записи рабочего времени"
                            )
                        }

                        TimeEntriesTable.update({
                            TimeEntriesTable.id eq entryId
                        }) {
                            it[TimeEntriesTable.userId] = userId
                            it[TimeEntriesTable.projectId] = projectId
                            it[TimeEntriesTable.subprojectId] =
                                subprojectId
                            it[projectName] = entry.projectName
                            it[date] = entryDate
                            it[hours] = entry.hours
                            it[workType] = entry.workType?.takeIf { value -> value in setOf("SHOREMONTAGE", "PRODUCTION") }
                            it[isRoad] = entry.isRoad
                            it[country] = existing[TimeEntriesTable.country]
                            it[comment] = entry.comment
                            it[synced] = entry.synced
                        }

                        TimeEntriesTable
                            .selectAll()
                            .where {
                                TimeEntriesTable.id eq entryId
                            }
                            .single()
                            .let(::mapTimeEntry) to true
                    } else {
                        if (
                            userId != session.userId &&
                            !PermissionMiddleware.canCreate(session.userId, Permission.TIMESHEET_ALL)
                        ) {
                            throw SecurityException("Access denied")
                        }

                        TimeEntriesTable.insert {
                            it[id] = entryId
                            it[TimeEntriesTable.userId] = userId
                            it[
                                TimeEntriesTable.projectId
                            ] = projectId
                            it[
                                TimeEntriesTable.subprojectId
                            ] = subprojectId
                            it[projectName] = entry.projectName
                            it[date] = entryDate
                            it[hours] = entry.hours
                            it[workType] = entry.workType?.takeIf { value -> value in setOf("SHOREMONTAGE", "PRODUCTION") }
                            it[isRoad] = entry.isRoad
                            it[country] = resolveWorkCountry(userId, entryDate)
                            it[comment] = entry.comment
                            it[synced] = entry.synced
                        }

                        TimeEntriesTable
                            .selectAll()
                            .where {
                                TimeEntriesTable.id eq entryId
                            }
                            .single()
                            .let(::mapTimeEntry) to false
                    }
                }
            } catch (e: SecurityException) {
                return@put call.respond(
                    HttpStatusCode.Forbidden,
                    e.message ?: "Access denied"
                )
            } catch (e: IllegalArgumentException) {
                return@put call.respond(
                    HttpStatusCode.BadRequest,
                    e.message ?: "Invalid subproject"
                )
            }

            call.respond(
                if (result.second) {
                    HttpStatusCode.OK
                } else {
                    HttpStatusCode.Created
                },
                result.first
            )
        }

        delete {
            val session = call.requireSession() ?: return@delete

            val entryId =
                call.request.queryParameters["entryId"]
                    .toRouteUuidOrNull()
                    ?: return@delete call.respond(
                        HttpStatusCode.BadRequest,
                        "Valid entryId required"
                    )

            val deleted = transaction {
                val existing = TimeEntriesTable
                    .selectAll()
                    .where { TimeEntriesTable.id eq entryId }
                    .singleOrNull()
                    ?: return@transaction 0

                if (
                    existing[TimeEntriesTable.userId].value != session.userId &&
                    !PermissionMiddleware.canDelete(session.userId, Permission.TIMESHEET_ALL)
                ) {
                    return@transaction -1
                }

                TimeEntriesTable.deleteWhere {
                    TimeEntriesTable.id eq entryId
                }
            }

            when {
                deleted < 0 -> call.respond(
                    HttpStatusCode.Forbidden,
                    "Access denied"
                )

                deleted == 0 -> call.respond(
                    HttpStatusCode.NotFound,
                    "Entry not found"
                )

                else -> call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}