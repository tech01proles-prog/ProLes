package com.proles.server.routes

import com.proles.server.config.NotificationService
import com.proles.server.config.PermissionMiddleware.checkPermission
import com.proles.server.config.SessionManager
import com.proles.server.data.*
import com.proles.server.model.*
import com.proles.server.services.SalaryComponentPeriodService
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.request.receive
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.datetime.LocalDate as KtLocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greaterEq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.lessEq
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.LocalDate as JavaLocalDate
import java.math.BigDecimal
import java.util.UUID

@Serializable
data class PayrollExportEmployeeDto(
    val userId: String,
    val name: String,
    val position: String,
    val role: String,
    val totalHours: Double,
    val workDays: Int,
    val fixed: Double,
    val piece: Double,
    val road: Double = 0.0,
    val hourly: Double,
    val bonus: Double,
    val salaryTotal: Double,
    val expensesTotal: Double,
    val expensesByCurrency: Map<String, Double>,
    val tripsCount: Int
)

@Serializable
data class PayrollExportResponse(
    val year: Int,
    val month: Int,
    val generatedAt: Long,
    val employees: List<PayrollExportEmployeeDto>
)

@Serializable
data class CopySalaryComponentsRequest(
    val userId: String,
    val year: Int,
    val month: Int
)

@Serializable
data class SelfPieceComponentRequest(
    val description: String,
    val amount: Double,
    val projectId: String? = null,
    val subprojectId: String? = null
)

@Serializable
data class ApplySalaryComponentRequest(
    val sourceComponentId: String,
    val employees: List<ApplySalaryComponentEmployee>,
    val allowDuplicates: Boolean = false
)

@Serializable
data class ApplySalaryComponentEmployee(
    val userId: String,
    val amount: Double? = null,
    val ratePerHour: Double? = null,
    val ratePerUnit: Double? = null,
    val commentFilter: String? = null,
    val workType: String? = null
)

@Serializable
data class DuplicateSalaryComponentApplyResponse(
    val code: String,
    val message: String,
    val employeeIds: List<String>
)

private data class PreparedSalaryComponentCopy(
    val userId: UUID,
    val amount: Double,
    val ratePerHour: Double?,
    val ratePerUnit: Double?,
    val commentFilter: String,
    val workType: String?
)

@Serializable
data class CalculateSalaryRequest(
    val userId: String,
    val year: Int,
    val month: Int,
    val withholdingAmount: Double = 0.0,
    val withholdingRepaymentAmount: Double = 0.0,
    val comment: String = "",
    val idempotencyKey: String? = null
)

@Serializable
data class PayrollBalanceSummaryDto(
  val userId: String,
  val balance: Double,
  val transactions: List<EmployeeBalanceTransactionDto> = emptyList()
)

@Serializable
data class PayrollAdjustmentBody(
  val userId: String,
  val year: Int,
  val month: Int,
  val withholdingAmount: Double = 0.0,
  val withholdingRepaymentAmount: Double = 0.0,
  val comment: String = ""
)


private data class ApplyComponentsResult(
    val createdIds: List<String>,
    val duplicateEmployeeIds: List<String>,
    val state: String
)

private data class PayrollStatusUpdateResult(
    val state: String,
    val employeeId: UUID,
    val year: Int,
    val month: Int,
    val amount: Double
)

private suspend fun ApplicationCall.checkPayrollSession(): SessionManager.Session? {
    val token = request.headers["X-Session-Token"]
    val session = SessionManager.validate(token)

    if (session == null) {
        respond(HttpStatusCode.Unauthorized, "Session expired")
        return null
    }

    return session
}

private val payrollStatuses =
    setOf("draft", "approved", "paid")

private val payrollStatusTransitions = mapOf("draft" to setOf("approved", "paid"), "approved" to setOf("draft", "paid"), "paid" to emptySet())

private fun validPayrollPeriod(
    year: Int,
    month: Int
): Boolean =
    year in 2000..2100 && month in 1..12

private fun validateSalaryComponent(body: SalaryComponentDto): String? {
    val pieceUnit = body.pieceUnit.trim().uppercase()
    if (body.type !in setOf("FIXED", "HOURLY", "PIECE", "BONUS", "PENALTY", "MARGIN_PERCENT", "ROAD")) {
        return "Unsupported salary component type"
    }
    if (body.type == "ROAD" && (!body.amount.isFinite() || body.amount <= 0.0)) {
        return "A road component requires a positive daily amount"
    }
    if (body.type == "HOURLY" && !body.workType.isNullOrBlank() &&
        body.workType.uppercase() !in setOf("SHOREMONTAGE_RF", "SHOREMONTAGE_RB", "PRODUCTION")) {
        return "Unsupported hourly work type"
    }
    if (body.type != "HOURLY" && !body.workType.isNullOrBlank()) {
        return "Work type is only valid for hourly components"
    }
    if (pieceUnit !in setOf("ENTRY", "DAY", "FIXED")) return "Unsupported piece unit"
    if (pieceUnit != "ENTRY" && body.type != "PIECE") {
        return "Piecework units are only valid for piecework components"
    }
    if (pieceUnit == "DAY" && body.type != "PIECE") {
        return "Day is only a valid unit for piecework components"
    }
    if (pieceUnit == "DAY" &&
        (!body.amount.isFinite() || body.amount < 1.0 || body.amount % 1.0 != 0.0)
    ) {
        return "A day-based piecework component requires a positive whole number of minimum days"
    }
    if (pieceUnit == "FIXED" && (!body.amount.isFinite() || body.amount <= 0.0)) {
        return "A fixed piecework component requires a positive amount"
    }
    return null
}

private fun parsePayrollDate(
    value: String?
): KtLocalDate? =
    value
        ?.trim()
        ?.takeIf(String::isNotBlank)
        ?.let {
            runCatching { KtLocalDate.parse(it) }.getOrNull()
        }

private fun hasDuplicateSalaryComponent(
    userId: UUID,
    type: String,
    projectId: UUID?,
    subprojectId: UUID?,
    year: Int,
    month: Int,
    excludedComponentId: UUID? = null
): Boolean {
    return SalaryComponentsTable.selectAll()
        .where {
            (SalaryComponentsTable.userId eq userId) and
                (SalaryComponentsTable.isActive eq true)
        }
        .any { row ->
            val id = row[SalaryComponentsTable.id].value
            val rowYear = row[SalaryComponentsTable.periodYear]
            val rowMonth = row[SalaryComponentsTable.periodMonth]
            val appliesToMonth = if (rowYear == null && rowMonth == null) {
                SalaryComponentPeriodService.legacyComponentApplies(
                    row[SalaryComponentsTable.type], year, month
                )
            } else {
                rowYear == year && rowMonth == month
            }
            // Duplicate identity is deliberately only type + project + subproject.
            // Rates, work subtype and effective dates do not create a different component.
            id != excludedComponentId &&
                appliesToMonth &&
                row[SalaryComponentsTable.type] == type &&
                row[SalaryComponentsTable.projectId]?.value == projectId &&
                row[SalaryComponentsTable.subprojectId]?.value == subprojectId
        }
}

private fun currentEmployeeBalance(userId: UUID): Double {
    val rows = EmployeeBalanceTransactionsTable.selectAll()
        .where { EmployeeBalanceTransactionsTable.userId eq userId }
        .toList()
    val rowsById = rows.associateBy { it[EmployeeBalanceTransactionsTable.id].value }
    return rows.sumOf { row ->
        val amount = row[EmployeeBalanceTransactionsTable.amount].toDouble()
        when (row[EmployeeBalanceTransactionsTable.transactionType]) {
            "WITHHOLDING", "ADJUSTMENT_INCREASE" -> amount
            "REPAYMENT", "ADJUSTMENT_DECREASE" -> -kotlin.math.abs(amount)
            // Legacy RESET rows already store the signed adjustment amount.
            "RESET" -> amount
            "REVERSAL" -> {
                val original = row[EmployeeBalanceTransactionsTable.reversedTransactionId]
                    ?.let { rowsById[it] }
                when (original?.get(EmployeeBalanceTransactionsTable.transactionType)) {
                    "WITHHOLDING", "ADJUSTMENT_INCREASE" -> amount
                    "REPAYMENT", "ADJUSTMENT_DECREASE" -> {
                        val originalAmount = original?.get(EmployeeBalanceTransactionsTable.amount)
                        if (originalAmount != null && originalAmount.signum() < 0 && amount > 0) amount else -amount
                    }
                    else -> 0.0
                }
            }
            else -> 0.0
        }
    }
}

private fun reverseSalaryBalanceTransactions(
    salaryRecordId: UUID,
    userId: UUID,
    createdBy: UUID,
    reason: String
) {
    val alreadyReversedIds = EmployeeBalanceTransactionsTable
        .selectAll()
        .where {
            EmployeeBalanceTransactionsTable.salaryRecordId eq salaryRecordId
        }
        .mapNotNull {
            it[EmployeeBalanceTransactionsTable.reversedTransactionId]
        }
        .toSet()

    val originals = EmployeeBalanceTransactionsTable
        .selectAll()
        .where {
            (EmployeeBalanceTransactionsTable.salaryRecordId eq salaryRecordId) and
                EmployeeBalanceTransactionsTable.reversedTransactionId.isNull()
        }
        .filter {
            it[EmployeeBalanceTransactionsTable.id].value !in alreadyReversedIds
        }

    val now = System.currentTimeMillis()

    originals.forEachIndexed { index, original ->
        val originalId =
            original[EmployeeBalanceTransactionsTable.id].value
        val originalType =
            original[EmployeeBalanceTransactionsTable.transactionType]
        val originalAmount =
            original[EmployeeBalanceTransactionsTable.amount]

        EmployeeBalanceTransactionsTable.insert {
            it[id] = UUID.randomUUID()
            it[EmployeeBalanceTransactionsTable.userId] = userId
            it[EmployeeBalanceTransactionsTable.salaryRecordId] =
                salaryRecordId
            it[transactionType] = "REVERSAL"
            it[amount] = originalAmount.abs().negate()
            it[comment] =
                "$reason: $originalType, операция $originalId"
            it[EmployeeBalanceTransactionsTable.createdBy] = createdBy
            it[createdAt] = now + index
            it[reversedTransactionId] = originalId
            it[idempotencyKey] =
                "salary:$salaryRecordId:reverse:$originalId"
        }
    }
}

private fun balanceTransactionDto(row: ResultRow): EmployeeBalanceTransactionDto {
    val creatorId = row[EmployeeBalanceTransactionsTable.createdBy].value
    val creatorName = UsersTable.selectAll().where { UsersTable.id eq creatorId }.limit(1).singleOrNull()?.get(UsersTable.name).orEmpty()
    return EmployeeBalanceTransactionDto(
        id = row[EmployeeBalanceTransactionsTable.id].value.toString(),
        userId = row[EmployeeBalanceTransactionsTable.userId].value.toString(),
        salaryRecordId = row[EmployeeBalanceTransactionsTable.salaryRecordId]?.value?.toString(),
        transactionType = row[EmployeeBalanceTransactionsTable.transactionType],
        amount = row[EmployeeBalanceTransactionsTable.amount].toDouble(),
        comment = row[EmployeeBalanceTransactionsTable.comment],
        createdBy = creatorId.toString(),
        createdByName = creatorName,
        createdAt = row[EmployeeBalanceTransactionsTable.createdAt],
        reversedTransactionId = row[EmployeeBalanceTransactionsTable.reversedTransactionId]?.toString()
    )
}

internal fun Route.payrollRoutes() {
    route("/api/v1/payroll") {
        // Сотрудники для управления зарплатой. Доступ определяется правом PAYROLL.view.
        get("/users") {
            if (!call.checkPermission(Permission.PAYROLL, "view")) return@get
            val users = transaction {
                UsersTable.selectAll()
                    .orderBy(UsersTable.lastName to SortOrder.ASC, UsersTable.firstName to SortOrder.ASC)
                    .map { row ->
                        UserDto(
                            id = row[UsersTable.id].value.toString(),
                            lastName = row[UsersTable.lastName],
                            firstName = row[UsersTable.firstName],
                            middleName = row[UsersTable.middleName],
                            name = row[UsersTable.name],
                            login = row[UsersTable.login],
                            email = row[UsersTable.email],
                            role = row[UsersTable.role],
                            position = row[UsersTable.position] ?: "",
                            defaultRateType = row[UsersTable.defaultRateType],
                            defaultRate = row[UsersTable.defaultRate],
                            defaultCurrency = row[UsersTable.defaultCurrency],
                            phone = row[UsersTable.phone],
                            telegramUsername = row[UsersTable.telegramUsername],
                            birthDate = row[UsersTable.birthDate]?.toString(),
                            positionId = row[UsersTable.positionId]?.value?.toString()
                        )
                    }
            }
            call.respond(HttpStatusCode.OK, users)
        }

        get("/balance/{userId}") {
            if (!call.checkPermission(Permission.PAYROLL, "view")) return@get
            val userId = runCatching { UUID.fromString(call.parameters["userId"]) }.getOrNull() ?: return@get call.respond(HttpStatusCode.BadRequest, "Invalid userId")
            val result = transaction {
                val rows = EmployeeBalanceTransactionsTable.selectAll()
                    .where { EmployeeBalanceTransactionsTable.userId eq userId }
                    .toList()
                val transactions = rows
                    .sortedByDescending { it[EmployeeBalanceTransactionsTable.createdAt] }
                    .map(::balanceTransactionDto)
                PayrollBalanceSummaryDto(userId.toString(), currentEmployeeBalance(userId), transactions)
            }
            call.respond(HttpStatusCode.OK, result)
        }

        post("/balance/{userId}/reset") {
            val session = call.checkPayrollSession() ?: return@post
            if (!session.role.equals("superadmin", ignoreCase = true)) {
                return@post call.respond(HttpStatusCode.Forbidden, "Only a superadmin can reset an employee balance")
            }

            val userId = runCatching {
                UUID.fromString(call.parameters["userId"])
            }.getOrNull() ?: return@post call.respond(HttpStatusCode.BadRequest, "Invalid userId")

            // Preserve the full audit trail: insert one adjustment for the exact current balance.
            // A second click is harmless because the transaction becomes a no-op once balance is zero.
            transaction {
                val currentBalance = currentEmployeeBalance(userId).toBigDecimal()
                val roundedBalance = currentBalance.setScale(2, java.math.RoundingMode.HALF_UP)

                if (roundedBalance.compareTo(BigDecimal.ZERO) != 0) {
                    EmployeeBalanceTransactionsTable.insert {
                        it[id] = UUID.randomUUID()
                        it[EmployeeBalanceTransactionsTable.userId] = userId
                        it[salaryRecordId] = null
                        it[transactionType] = if (roundedBalance.signum() > 0) {
                            "ADJUSTMENT_DECREASE"
                        } else {
                            "ADJUSTMENT_INCREASE"
                        }
                        it[amount] = roundedBalance.abs()
                        it[comment] = "Обнуление баланса удержаний"
                        it[createdBy] = session.userId
                        it[createdAt] = System.currentTimeMillis()
                    }
                }
            }

            call.respond(HttpStatusCode.NoContent)
        }

        // Получить все компоненты зарплаты (для CostCalculationPage)
        get("/components/all") {
            if (!call.checkPermission(Permission.PAYROLL, "view")) return@get
            val components = transaction {
                SalaryComponentsTable.selectAll()
                    .orderBy(SalaryComponentsTable.type to SortOrder.ASC)
                    .map { row ->
                        SalaryComponentDto(
                            id = row[SalaryComponentsTable.id].value.toString(),
                            userId = row[SalaryComponentsTable.userId].value.toString(),
                            type = row[SalaryComponentsTable.type],
                            amount = row[SalaryComponentsTable.amount],
                            projectId = row[SalaryComponentsTable.projectId]?.value?.toString(),
                            subprojectId = row[SalaryComponentsTable.subprojectId]?.value?.toString(),
                            subprojectName = row[SalaryComponentsTable.subprojectId]?.value?.let { subprojectId -> SubprojectsTable.selectAll().where { SubprojectsTable.id eq subprojectId }.limit(1).singleOrNull()?.get(SubprojectsTable.name) }.orEmpty(),
                            ratePerHour = row[SalaryComponentsTable.ratePerHour],
                            ratePerUnit = row[SalaryComponentsTable.ratePerUnit],
                            description = row[SalaryComponentsTable.description],
                            commentFilter = row[SalaryComponentsTable.commentFilter],
                            workType = row[SalaryComponentsTable.workType],
                            pieceUnit = row[SalaryComponentsTable.pieceUnit],
                            effectiveFrom = row[SalaryComponentsTable.effectiveFrom].toString(),
                            effectiveTo = row[SalaryComponentsTable.effectiveTo]?.toString(),
                            periodYear = row[SalaryComponentsTable.periodYear],
                            periodMonth = row[SalaryComponentsTable.periodMonth],
                            sourceComponentId = row[SalaryComponentsTable.sourceComponentId]?.toString(),
                            renew = row[SalaryComponentsTable.renew],
                            isActive = row[SalaryComponentsTable.isActive],
                            selfSubmitted = row[SalaryComponentsTable.selfSubmitted]
                        )
                    }
            }
            call.respond(HttpStatusCode.OK, components)
        }

        // Employee self-service: return ONLY components personally submitted by the signed-in employee.
        // This endpoint deliberately does not accept a userId and never returns employer-configured rates.
        get("/components/self/piece") {
            val session = call.checkPayrollSession() ?: return@get
            val today = JavaLocalDate.now()
            val year = call.request.queryParameters["year"]?.toIntOrNull() ?: today.year
            val month = call.request.queryParameters["month"]?.toIntOrNull() ?: today.monthValue
            if (!validPayrollPeriod(year, month)) {
                return@get call.respond(HttpStatusCode.BadRequest, "Invalid payroll period")
            }

            val monthStart = KtLocalDate(year, month, 1)
            val monthEnd = KtLocalDate(
                year,
                month,
                java.time.YearMonth.of(year, month).lengthOfMonth()
            )
            val components = transaction {
                SalaryComponentsTable.selectAll()
                    .where {
                        (SalaryComponentsTable.userId eq session.userId) and
                            (SalaryComponentsTable.selfSubmitted eq true) and
                            (SalaryComponentsTable.type eq "PIECE") and
                            (SalaryComponentsTable.pieceUnit eq "FIXED") and
                            (SalaryComponentsTable.isActive eq true)
                    }
                    .toList()
                    .filter { row ->
                        val componentYear = row[SalaryComponentsTable.periodYear]
                        val componentMonth = row[SalaryComponentsTable.periodMonth]
                        componentYear == year &&
                            componentMonth == month &&
                            row[SalaryComponentsTable.effectiveFrom] <= monthEnd &&
                            (row[SalaryComponentsTable.effectiveTo] == null ||
                                row[SalaryComponentsTable.effectiveTo]!! >= monthStart)
                    }
                    .sortedByDescending { it[SalaryComponentsTable.id].value.toString() }
                    .map { row ->
                        val subprojectId = row[SalaryComponentsTable.subprojectId]?.value
                        SalaryComponentDto(
                            id = row[SalaryComponentsTable.id].value.toString(),
                            userId = session.userId.toString(),
                            type = "PIECE",
                            amount = row[SalaryComponentsTable.amount],
                            projectId = row[SalaryComponentsTable.projectId]?.value?.toString(),
                            subprojectId = subprojectId?.toString(),
                            subprojectName = subprojectId?.let { id ->
                                SubprojectsTable.selectAll()
                                    .where { SubprojectsTable.id eq id }
                                    .limit(1)
                                    .singleOrNull()
                                    ?.get(SubprojectsTable.name)
                            }.orEmpty(),
                            description = row[SalaryComponentsTable.description],
                            effectiveFrom = row[SalaryComponentsTable.effectiveFrom].toString(),
                            effectiveTo = row[SalaryComponentsTable.effectiveTo]?.toString(),
                            periodYear = row[SalaryComponentsTable.periodYear],
                            periodMonth = row[SalaryComponentsTable.periodMonth],
                            pieceUnit = "FIXED",
                            isActive = true,
                            selfSubmitted = true
                        )
                    }
            }
            call.respond(HttpStatusCode.OK, components)
        }

        // Employee may submit only their own fixed piecework item. Identity and period are server-owned.
        post("/components/self/piece") {
            val session = call.checkPayrollSession() ?: return@post
            val body = runCatching { call.receive<SelfPieceComponentRequest>() }
                .getOrElse {
                    return@post call.respond(HttpStatusCode.BadRequest, "Invalid JSON: ${it.message}")
                }
            val description = body.description.trim()
            if (description.isBlank() || description.length > 500) {
                return@post call.respond(
                    HttpStatusCode.BadRequest,
                    "Укажите описание сдельной работы (до 500 символов)"
                )
            }
            if (!body.amount.isFinite() || body.amount <= 0.0) {
                return@post call.respond(HttpStatusCode.BadRequest, "Сумма должна быть больше нуля")
            }

            val projectId = if (body.projectId.isNullOrBlank()) {
                null
            } else {
                runCatching { UUID.fromString(body.projectId) }.getOrNull()
                    ?: return@post call.respond(HttpStatusCode.BadRequest, "Invalid projectId")
            }
            val subprojectId = if (body.subprojectId.isNullOrBlank()) {
                null
            } else {
                runCatching { UUID.fromString(body.subprojectId) }.getOrNull()
                    ?: return@post call.respond(HttpStatusCode.BadRequest, "Invalid subprojectId")
            }
            if (subprojectId != null && projectId == null) {
                return@post call.respond(HttpStatusCode.BadRequest, "Для подпроекта необходимо выбрать проект")
            }

            val referencesValid = transaction {
                val projectExists = projectId?.let { selectedProjectId ->
                    ProjectsTable.selectAll()
                        .where { ProjectsTable.id eq selectedProjectId }
                        .limit(1)
                        .any()
                } ?: true
                val subprojectBelongsToProject = subprojectId?.let { selectedSubprojectId ->
                    projectId?.let { selectedProjectId ->
                        SubprojectsTable.selectAll()
                            .where {
                                (SubprojectsTable.id eq selectedSubprojectId) and
                                    (SubprojectsTable.projectId eq selectedProjectId)
                            }
                            .limit(1)
                            .any()
                    } ?: false
                } ?: true
                projectExists && subprojectBelongsToProject
            }
            if (!referencesValid) {
                return@post call.respond(HttpStatusCode.BadRequest, "Проект или подпроект не найден")
            }

            val today = JavaLocalDate.now()
            val year = today.year
            val month = today.monthValue
            val monthStart = KtLocalDate(year, month, 1)
            val componentId = UUID.randomUUID()
            transaction {
                SalaryComponentsTable.insert {
                    it[SalaryComponentsTable.id] = componentId
                    it[SalaryComponentsTable.userId] = session.userId
                    it[SalaryComponentsTable.type] = "PIECE"
                    it[SalaryComponentsTable.amount] = body.amount
                    if (projectId != null) it[SalaryComponentsTable.projectId] = projectId
                    if (subprojectId != null) it[SalaryComponentsTable.subprojectId] = subprojectId
                    it[SalaryComponentsTable.description] = description
                    it[SalaryComponentsTable.commentFilter] = ""
                    it[SalaryComponentsTable.workType] = null
                    it[SalaryComponentsTable.pieceUnit] = "FIXED"
                    it[SalaryComponentsTable.effectiveFrom] = monthStart
                    it[SalaryComponentsTable.periodYear] = year
                    it[SalaryComponentsTable.periodMonth] = month
                    it[SalaryComponentsTable.renew] = false
                    it[SalaryComponentsTable.isActive] = true
                    it[SalaryComponentsTable.selfSubmitted] = true
                }
            }

            call.respond(HttpStatusCode.Created, mapOf("id" to componentId.toString()))
        }

        // Получить компоненты зарплаты пользователя
        get("/components/{userId}") {
            if (!call.checkPermission(Permission.PAYROLL, "view")) return@get
            val userId = runCatching {
                UUID.fromString(call.parameters["userId"])
            }.getOrNull() ?: return@get call.respond(HttpStatusCode.BadRequest)
            val today = JavaLocalDate.now()
            val year = call.request.queryParameters["year"]?.toIntOrNull() ?: today.year
            val month = call.request.queryParameters["month"]?.toIntOrNull() ?: today.monthValue
            if (month !in 1..12) return@get call.respond(HttpStatusCode.BadRequest, "Invalid period")
            SalaryComponentPeriodService.ensureMonth(userId, year, month)
            val monthStart = KtLocalDate(year, month, 1)
            val monthEnd = KtLocalDate(year, month, java.time.YearMonth.of(year, month).lengthOfMonth())
            val components = transaction {
                SalaryComponentsTable.selectAll()
                    .where { SalaryComponentsTable.userId eq userId }
                    .toList()
                    .filter { row ->
                        if (!row[SalaryComponentsTable.isActive]) return@filter false
                        val componentYear = row[SalaryComponentsTable.periodYear]
                        val componentMonth = row[SalaryComponentsTable.periodMonth]
                        val isLegacy = componentYear == null && componentMonth == null
                        val type = row[SalaryComponentsTable.type]
                        val belongsToMonth = if (isLegacy) {
                            SalaryComponentPeriodService.legacyComponentApplies(type, year, month)
                        } else {
                            componentYear == year && componentMonth == month
                        }
                        val from = row[SalaryComponentsTable.effectiveFrom]
                        val to = row[SalaryComponentsTable.effectiveTo]
                        belongsToMonth && from <= monthEnd && (to == null || to >= monthStart)
                    }
                    .sortedWith(
                        compareBy<ResultRow> { it[SalaryComponentsTable.type] }
                            .thenBy { it[SalaryComponentsTable.id].value.toString() }
                    )
                    .map { row ->
                        val subprojectId = row[SalaryComponentsTable.subprojectId]?.value
                        SalaryComponentDto(
                            id = row[SalaryComponentsTable.id].value.toString(),
                            userId = row[SalaryComponentsTable.userId].value.toString(),
                            type = row[SalaryComponentsTable.type],
                            amount = row[SalaryComponentsTable.amount],
                            projectId = row[SalaryComponentsTable.projectId]?.value?.toString(),
                            subprojectId = subprojectId?.toString(),
                            subprojectName = subprojectId?.let { id ->
                                SubprojectsTable.selectAll().where { SubprojectsTable.id eq id }
                                    .limit(1).singleOrNull()?.get(SubprojectsTable.name)
                            }.orEmpty(),
                            ratePerHour = row[SalaryComponentsTable.ratePerHour],
                            ratePerUnit = row[SalaryComponentsTable.ratePerUnit],
                            description = row[SalaryComponentsTable.description],
                            commentFilter = row[SalaryComponentsTable.commentFilter],
                            workType = row[SalaryComponentsTable.workType],
                            pieceUnit = row[SalaryComponentsTable.pieceUnit],
                            effectiveFrom = row[SalaryComponentsTable.effectiveFrom].toString(),
                            effectiveTo = row[SalaryComponentsTable.effectiveTo]?.toString(),
                            periodYear = row[SalaryComponentsTable.periodYear],
                            periodMonth = row[SalaryComponentsTable.periodMonth],
                            sourceComponentId = row[SalaryComponentsTable.sourceComponentId]?.toString(),
                            renew = row[SalaryComponentsTable.renew],
                            isActive = row[SalaryComponentsTable.isActive],
                            selfSubmitted = row[SalaryComponentsTable.selfSubmitted]
                        )
                    }
            }
            call.respond(HttpStatusCode.OK, components)
        }

        // Дополнить выбранный месяц одноразовыми компонентами из предыдущего.
        post("/components/copy-previous") {
            if (!call.checkPermission(Permission.PAYROLL, "create")) return@post
            val body = runCatching { call.receive<CopySalaryComponentsRequest>() }
                .getOrElse { return@post call.respond(HttpStatusCode.BadRequest, "Invalid JSON: ${it.message}") }
            val userId = runCatching { UUID.fromString(body.userId) }.getOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest, "Invalid userId")
            if (!validPayrollPeriod(body.year, body.month)) {
                return@post call.respond(HttpStatusCode.BadRequest, "Invalid payroll period")
            }
            val copied = SalaryComponentPeriodService.copyMissingFromPrevious(userId, body.year, body.month)
            call.respond(HttpStatusCode.OK, mapOf("copied" to copied))
        }

        // Добавить компонент зарплаты
        post("/components") {
            if (!call.checkPermission(Permission.PAYROLL, "create")) return@post

            val body = try { call.receive<SalaryComponentDto>() }
            catch (e: Exception) {
                return@post call.respond(HttpStatusCode.BadRequest, "Invalid JSON: ${e.message}")
            }


            validateSalaryComponent(body)?.let {
                return@post call.respond(HttpStatusCode.BadRequest, it)
            }

            val userId = runCatching { UUID.fromString(body.userId) }.getOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest, "Invalid userId")

            val projectId = body.projectId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val subprojectId = body.subprojectId?.takeIf(String::isNotBlank)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: body.subprojectId?.takeIf(String::isNotBlank)?.let { return@post call.respond(HttpStatusCode.BadRequest, "Invalid subprojectId") }
            val effectiveFrom = parsePayrollDate(body.effectiveFrom)
                ?: return@post call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid effectiveFrom"
                )

            val effectiveTo = if (body.effectiveTo.isNullOrBlank()) {
                null
            } else {
                parsePayrollDate(body.effectiveTo)
                    ?: return@post call.respond(
                        HttpStatusCode.BadRequest,
                        "Invalid effectiveTo"
                    )
            }

            val periodYear = body.periodYear ?: effectiveFrom.year
            val periodMonth = body.periodMonth ?: effectiveFrom.monthNumber
            if (!validPayrollPeriod(periodYear, periodMonth) ||
                effectiveFrom.year != periodYear || effectiveFrom.monthNumber != periodMonth
            ) {
                return@post call.respond(HttpStatusCode.BadRequest, "Component dates must belong to its month")
            }
            if (effectiveTo != null && effectiveTo < effectiveFrom) {
                return@post call.respond(
                    HttpStatusCode.BadRequest,
                    "effectiveTo precedes effectiveFrom"
                )
            }

            if (!body.amount.isFinite() || body.amount < 0.0) {
                return@post call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid amount"
                )
            }

            if (subprojectId != null && projectId == null) return@post call.respond(HttpStatusCode.BadRequest, "Project is required for subproject")
            if (subprojectId != null && transaction { SubprojectsTable.selectAll().where { (SubprojectsTable.id eq subprojectId) and (SubprojectsTable.projectId eq requireNotNull(projectId)) }.limit(1).none() }) return@post call.respond(HttpStatusCode.BadRequest, "Subproject does not belong to project")

            if (!body.allowDuplicate && transaction {
                    hasDuplicateSalaryComponent(userId, body.type, projectId, subprojectId, periodYear, periodMonth)
                }) {
                return@post call.respond(
                    HttpStatusCode.Conflict,
                    mapOf(
                        "code" to "duplicate_component",
                        "message" to "Такой компонент уже есть. Всё равно добавить новый компонент?"
                    )
                )
            }

            val componentId = UUID.randomUUID()
            transaction {
                SalaryComponentsTable.insert {
                    it[SalaryComponentsTable.id] = componentId
                    it[SalaryComponentsTable.userId] = userId
                    it[SalaryComponentsTable.type] = body.type
                    it[SalaryComponentsTable.amount] = body.amount
                    if (projectId != null) it[SalaryComponentsTable.projectId] = projectId
                    if (subprojectId != null) it[SalaryComponentsTable.subprojectId] = subprojectId
                    if (body.ratePerHour != null) it[SalaryComponentsTable.ratePerHour] = body.ratePerHour
                    if (body.ratePerUnit != null) it[SalaryComponentsTable.ratePerUnit] = body.ratePerUnit
                    it[SalaryComponentsTable.description] = body.description
                    it[SalaryComponentsTable.commentFilter] =
                        if (body.type == "HOURLY" || body.type == "PIECE") body.commentFilter.trim() else ""
                    it[SalaryComponentsTable.workType] =
                        if (body.type == "HOURLY") body.workType?.uppercase() else null
                    it[SalaryComponentsTable.pieceUnit] =
                        if (body.type == "PIECE") body.pieceUnit.trim().uppercase() else "ENTRY"
                    it[SalaryComponentsTable.effectiveFrom] = effectiveFrom
                    if (effectiveTo != null) it[SalaryComponentsTable.effectiveTo] = effectiveTo
                    it[SalaryComponentsTable.periodYear] = periodYear
                    it[SalaryComponentsTable.periodMonth] = periodMonth
                    it[SalaryComponentsTable.renew] = body.type == "HOURLY" || body.type == "ROAD" || body.renew
                }
            }

            call.respond(HttpStatusCode.Created, mapOf("id" to componentId.toString()))
        }

        // Массово применить выбранный компонент к другим сотрудникам.
        post("/components/apply-to") {
            if (!call.checkPermission(Permission.PAYROLL, "create")) return@post
            val body = runCatching { call.receive<ApplySalaryComponentRequest>() }
                .getOrElse { return@post call.respond(HttpStatusCode.BadRequest, "Invalid JSON: ${it.message}") }
            val sourceId = runCatching { UUID.fromString(body.sourceComponentId) }.getOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest, "Invalid sourceComponentId")
            if (body.employees.isEmpty()) {
                return@post call.respond(HttpStatusCode.BadRequest, "Выберите хотя бы одного сотрудника")
            }

            val requestedEmployees = body.employees
                .distinctBy { it.userId.trim() }
                .map { employee ->
                    val userId = runCatching { UUID.fromString(employee.userId) }.getOrNull()
                        ?: return@post call.respond(HttpStatusCode.BadRequest, "Invalid employee userId")
                    Triple(userId, employee, employee.userId)
                }

            val result = transaction {
                val source = SalaryComponentsTable.selectAll()
                    .where { SalaryComponentsTable.id eq sourceId }
                    .singleOrNull() ?: return@transaction null

                val sourceYear = source[SalaryComponentsTable.periodYear]
                    ?: source[SalaryComponentsTable.effectiveFrom].year
                val sourceMonth = source[SalaryComponentsTable.periodMonth]
                    ?: source[SalaryComponentsTable.effectiveFrom].monthNumber
                if (!validPayrollPeriod(sourceYear, sourceMonth)) {
                    return@transaction ApplyComponentsResult(emptyList(), emptyList(), "invalid_period")
                }

                val projectId = source[SalaryComponentsTable.projectId]?.value
                val subprojectId = source[SalaryComponentsTable.subprojectId]?.value
                val componentType = source[SalaryComponentsTable.type]

                val missingUsers = requestedEmployees.filter { (userId, _, _) ->
                    UsersTable.selectAll().where { UsersTable.id eq userId }.limit(1).none()
                }
                if (missingUsers.isNotEmpty()) {
                    return@transaction ApplyComponentsResult(
                        emptyList(),
                        emptyList(),
                        "employee_not_found"
                    )
                }

                val duplicateIds = requestedEmployees.filter { (userId, _, _) ->
                    hasDuplicateSalaryComponent(
                        userId = userId,
                        type = componentType,
                        projectId = projectId,
                        subprojectId = subprojectId,
                        year = sourceYear,
                        month = sourceMonth
                    )
                }.map { it.first.toString() }

                if (duplicateIds.isNotEmpty() && !body.allowDuplicates) {
                    return@transaction ApplyComponentsResult(emptyList(), duplicateIds, "duplicates")
                }

                val preparedCopies = requestedEmployees.map { (userId, overrides, _) ->
                    val amount = overrides.amount ?: source[SalaryComponentsTable.amount]
                    val ratePerHour = overrides.ratePerHour ?: source[SalaryComponentsTable.ratePerHour]
                    val ratePerUnit = overrides.ratePerUnit ?: source[SalaryComponentsTable.ratePerUnit]
                    val commentFilter = overrides.commentFilter ?: source[SalaryComponentsTable.commentFilter]
                    val workType = overrides.workType?.uppercase()
                        ?: source[SalaryComponentsTable.workType]

                    val invalidValues = !amount.isFinite() || amount < 0.0 ||
                        (componentType == "ROAD" && amount <= 0.0) ||
                        (ratePerHour != null && (!ratePerHour.isFinite() || ratePerHour < 0.0)) ||
                        (ratePerUnit != null && (!ratePerUnit.isFinite() || ratePerUnit < 0.0)) ||
                        (componentType == "PIECE" && source[SalaryComponentsTable.pieceUnit].uppercase() == "DAY" &&
                            (amount < 1.0 || amount % 1.0 != 0.0)) ||
                        (componentType == "PIECE" && source[SalaryComponentsTable.pieceUnit].uppercase() == "FIXED" && amount <= 0.0) ||
                        (componentType == "HOURLY" &&
                            (workType.isNullOrBlank() || workType.uppercase() !in setOf("SHOREMONTAGE_RF", "SHOREMONTAGE_RB", "PRODUCTION")))
                    if (invalidValues) {
                        return@transaction ApplyComponentsResult(emptyList(), emptyList(), "invalid_values")
                    }

                    PreparedSalaryComponentCopy(
                        userId = userId,
                        amount = amount,
                        ratePerHour = ratePerHour,
                        ratePerUnit = ratePerUnit,
                        commentFilter = commentFilter,
                        workType = workType
                    )
                }

                val createdIds = preparedCopies.map { prepared ->
                    val componentId = UUID.randomUUID()
                    SalaryComponentsTable.insert {
                        it[SalaryComponentsTable.id] = componentId
                        it[SalaryComponentsTable.userId] = prepared.userId
                        it[SalaryComponentsTable.type] = componentType
                        it[SalaryComponentsTable.amount] = prepared.amount
                        it[SalaryComponentsTable.projectId] = projectId
                        it[SalaryComponentsTable.subprojectId] = subprojectId
                        it[SalaryComponentsTable.ratePerHour] = prepared.ratePerHour
                        it[SalaryComponentsTable.ratePerUnit] = prepared.ratePerUnit
                        it[SalaryComponentsTable.description] = source[SalaryComponentsTable.description]
                        it[SalaryComponentsTable.commentFilter] =
                            if (componentType == "HOURLY" || componentType == "PIECE") prepared.commentFilter.trim() else ""
                        it[SalaryComponentsTable.workType] =
                            if (componentType == "HOURLY") prepared.workType else null
                        it[SalaryComponentsTable.pieceUnit] = source[SalaryComponentsTable.pieceUnit]
                        it[SalaryComponentsTable.effectiveFrom] = source[SalaryComponentsTable.effectiveFrom]
                        it[SalaryComponentsTable.effectiveTo] = source[SalaryComponentsTable.effectiveTo]
                        it[SalaryComponentsTable.periodYear] = sourceYear
                        it[SalaryComponentsTable.periodMonth] = sourceMonth
                        // A copied component is an independent row for the target employee.
                        it[SalaryComponentsTable.sourceComponentId] = null
                        it[SalaryComponentsTable.renew] = source[SalaryComponentsTable.renew]
                        it[SalaryComponentsTable.isActive] = true
                    }
                    componentId.toString()
                }

                ApplyComponentsResult(createdIds, duplicateIds, "created")
            } ?: return@post call.respond(HttpStatusCode.NotFound, "Source component not found")

            when (result.state) {
                "duplicates" -> return@post call.respond(
                    HttpStatusCode.Conflict,
                    DuplicateSalaryComponentApplyResponse(
                        code = "duplicate_component",
                        message = "У некоторых сотрудников такой компонент уже есть. Всё равно добавить новый компонент?",
                        employeeIds = result.duplicateEmployeeIds
                    )
                )
                "employee_not_found" -> return@post call.respond(HttpStatusCode.BadRequest, "Один или несколько сотрудников не найдены")
                "invalid_period" -> return@post call.respond(HttpStatusCode.BadRequest, "Invalid component period")
                "invalid_values" -> return@post call.respond(HttpStatusCode.BadRequest, "Проверьте ставки и вид работы компонентов")
            }

            call.respond(HttpStatusCode.Created, mapOf("createdIds" to result.createdIds))
        }

        // 🗑 Удалить компонент зарплаты
        delete("/components/{componentId}") {
            if (!call.checkPermission(Permission.PAYROLL, "delete")) return@delete
            val componentId = runCatching {
                UUID.fromString(call.parameters["componentId"])
            }.getOrNull() ?: return@delete call.respond(HttpStatusCode.BadRequest, "Invalid componentId")

            // Проверяем, что компонент принадлежит пользователю (или текущий пользователь — админ)
            val componentOwner = transaction {
                SalaryComponentsTable.selectAll()
                    .where { SalaryComponentsTable.id eq componentId }
                    .singleOrNull()?.get(SalaryComponentsTable.userId)?.value
            }

            if (componentOwner == null) {
                return@delete call.respond(HttpStatusCode.NotFound, "Component not found")
            }

            // PAYROLL.delete уже проверен выше: пользователь с этим правом может управлять
            // компонентами выбранного сотрудника, так же как своими.

            val component = transaction {
                SalaryComponentsTable.selectAll()
                    .where { SalaryComponentsTable.id eq componentId }
                    .singleOrNull()
            } ?: return@delete call.respond(HttpStatusCode.NotFound, "Component not found")

            val periodYear = call.request.queryParameters["year"]?.toIntOrNull()
                ?: JavaLocalDate.now().year
            val periodMonth = call.request.queryParameters["month"]?.toIntOrNull()
                ?: JavaLocalDate.now().monthValue
            if (!validPayrollPeriod(periodYear, periodMonth)) {
                return@delete call.respond(HttpStatusCode.BadRequest, "Invalid payroll period")
            }
            val storedYear = component[SalaryComponentsTable.periodYear]
            val storedMonth = component[SalaryComponentsTable.periodMonth]
            if (storedYear != null && (storedYear != periodYear || storedMonth != periodMonth)) {
                return@delete call.respond(HttpStatusCode.BadRequest, "Component does not belong to selected month")
            }

            transaction {
                if (storedYear == null) {
                    // Legacy row: close it at the end of the month before the selected one.
                    val previousMonthEnd = KtLocalDate.parse(
                        JavaLocalDate.of(periodYear, periodMonth, 1).minusDays(1).toString()
                    )
                    val currentEnd = component[SalaryComponentsTable.effectiveTo]
                    if (component[SalaryComponentsTable.effectiveFrom] > previousMonthEnd) {
                        // The component had not started before the selected month; there is no past to preserve.
                        SalaryComponentsTable.update({ SalaryComponentsTable.id eq componentId }) {
                            it[SalaryComponentsTable.isActive] = false
                        }
                    } else {
                        val end = if (currentEnd == null || currentEnd > previousMonthEnd) previousMonthEnd else currentEnd
                        SalaryComponentsTable.update({ SalaryComponentsTable.id eq componentId }) {
                            it[SalaryComponentsTable.effectiveTo] = end
                        }
                    }
                } else {
                    // Month-specific row: deactivate only this snapshot.
                    SalaryComponentsTable.update({ SalaryComponentsTable.id eq componentId }) {
                        it[SalaryComponentsTable.isActive] = false
                    }
                }
            }

            call.respond(HttpStatusCode.NoContent)
        }

        // ✏️ Редактировать компонент зарплаты
        put("/components/{componentId}") {
            if (!call.checkPermission(Permission.PAYROLL, "edit")) return@put

            val componentId = runCatching {
                UUID.fromString(call.parameters["componentId"])
            }.getOrNull() ?: return@put call.respond(HttpStatusCode.BadRequest, "Invalid componentId")

            val body = try { call.receive<SalaryComponentDto>() }
            catch (e: Exception) {
                return@put call.respond(HttpStatusCode.BadRequest, "Invalid JSON: ${e.message}")
            }

            // Проверяем, что компонент принадлежит пользователю (или текущий пользователь — админ)
            val componentOwner = transaction {
                SalaryComponentsTable.selectAll()
                    .where { SalaryComponentsTable.id eq componentId }
                    .singleOrNull()?.get(SalaryComponentsTable.userId)?.value
            }

            if (componentOwner == null) {
                return@put call.respond(HttpStatusCode.NotFound, "Component not found")
            }

            // PAYROLL.edit уже проверен выше: пользователь с этим правом может изменять
            // компоненты выбранного сотрудника.

            validateSalaryComponent(body)?.let {
                return@put call.respond(HttpStatusCode.BadRequest, it)
            }

            val userId = runCatching { UUID.fromString(body.userId) }.getOrNull()
                ?: return@put call.respond(HttpStatusCode.BadRequest, "Invalid userId")

            val projectId = body.projectId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val subprojectId = body.subprojectId?.takeIf(String::isNotBlank)?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: body.subprojectId?.takeIf(String::isNotBlank)?.let { return@put call.respond(HttpStatusCode.BadRequest, "Invalid subprojectId") }
            val effectiveFrom = parsePayrollDate(body.effectiveFrom)
                ?: return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid effectiveFrom"
                )

            val effectiveTo = if (body.effectiveTo.isNullOrBlank()) {
                null
            } else {
                parsePayrollDate(body.effectiveTo)
                    ?: return@put call.respond(
                        HttpStatusCode.BadRequest,
                        "Invalid effectiveTo"
                    )
            }

            if (effectiveTo != null && effectiveTo < effectiveFrom) {
                return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "effectiveTo precedes effectiveFrom"
                )
            }

            if (!body.amount.isFinite() || body.amount < 0.0) {
                return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid amount"
                )
            }

            if (subprojectId != null && projectId == null) return@put call.respond(HttpStatusCode.BadRequest, "Project is required for subproject")

            if (subprojectId != null && transaction { SubprojectsTable.selectAll().where { (SubprojectsTable.id eq subprojectId) and (SubprojectsTable.projectId eq requireNotNull(projectId)) }.limit(1).none() }) return@put call.respond(HttpStatusCode.BadRequest, "Subproject does not belong to project")

            val periodYear = body.periodYear ?: effectiveFrom.year
            val periodMonth = body.periodMonth ?: effectiveFrom.monthNumber
            if (!validPayrollPeriod(periodYear, periodMonth) ||
                effectiveFrom.year != periodYear || effectiveFrom.monthNumber != periodMonth
            ) {
                return@put call.respond(HttpStatusCode.BadRequest, "Component dates must belong to its month")
            }
            if (effectiveTo != null && effectiveTo < effectiveFrom) {
                return@put call.respond(HttpStatusCode.BadRequest, "effectiveTo precedes effectiveFrom")
            }
            if (!body.amount.isFinite() || body.amount < 0.0) {
                return@put call.respond(HttpStatusCode.BadRequest, "Invalid amount")
            }

            val existingPeriod = transaction {
                SalaryComponentsTable.selectAll()
                    .where { SalaryComponentsTable.id eq componentId }
                    .singleOrNull()
                    ?.let { it[SalaryComponentsTable.periodYear] to it[SalaryComponentsTable.periodMonth] }
            } ?: return@put call.respond(HttpStatusCode.NotFound, "Component not found")
            if (existingPeriod.first != null &&
                (existingPeriod.first != periodYear || existingPeriod.second != periodMonth)
            ) {
                return@put call.respond(HttpStatusCode.BadRequest, "Component does not belong to selected month")
            }

            if (!body.allowDuplicate && transaction {
                    hasDuplicateSalaryComponent(
                        userId = userId,
                        type = body.type,
                        projectId = projectId,
                        subprojectId = subprojectId,
                        year = periodYear,
                        month = periodMonth,
                        excludedComponentId = componentId
                    )
                }) {
                return@put call.respond(
                    HttpStatusCode.Conflict,
                    mapOf(
                        "code" to "duplicate_component",
                        "message" to "Такой компонент уже есть. Всё равно добавить новый компонент?"
                    )
                )
            }

            val savedId = transaction {
                val existing = SalaryComponentsTable.selectAll()
                    .where { SalaryComponentsTable.id eq componentId }
                    .single()
                val oldYear = existing[SalaryComponentsTable.periodYear]
                val oldMonth = existing[SalaryComponentsTable.periodMonth]
                val isLegacy = oldYear == null && oldMonth == null

                if (isLegacy) {
                    // Never edit the legacy row in place: its past-month values must remain intact.
                    val monthStart = KtLocalDate(periodYear, periodMonth, 1)
                    val previousMonthEnd = KtLocalDate.parse(
                        JavaLocalDate.of(periodYear, periodMonth, 1).minusDays(1).toString()
                    )
                    val oldEnd = existing[SalaryComponentsTable.effectiveTo]
                    if (existing[SalaryComponentsTable.effectiveFrom] > previousMonthEnd) {
                        // This legacy component had no pre-existing month history.
                        SalaryComponentsTable.update({ SalaryComponentsTable.id eq componentId }) {
                            it[SalaryComponentsTable.isActive] = false
                        }
                    } else {
                        val clippedEnd = if (oldEnd == null || oldEnd > previousMonthEnd) previousMonthEnd else oldEnd
                        SalaryComponentsTable.update({ SalaryComponentsTable.id eq componentId }) {
                            it[SalaryComponentsTable.effectiveTo] = clippedEnd
                        }
                    }

                    val newId = UUID.randomUUID()
                    SalaryComponentsTable.insert {
                        it[SalaryComponentsTable.id] = newId
                        it[SalaryComponentsTable.userId] = userId
                        it[SalaryComponentsTable.type] = body.type
                        it[SalaryComponentsTable.amount] = body.amount
                        it[SalaryComponentsTable.projectId] = projectId
                        it[SalaryComponentsTable.subprojectId] = subprojectId
                        it[SalaryComponentsTable.ratePerHour] = body.ratePerHour
                        it[SalaryComponentsTable.ratePerUnit] = body.ratePerUnit
                        it[SalaryComponentsTable.description] = body.description
                        it[SalaryComponentsTable.commentFilter] =
                            if (body.type == "HOURLY" || body.type == "PIECE") body.commentFilter.trim() else ""
                        it[SalaryComponentsTable.workType] =
                            if (body.type == "HOURLY") body.workType?.uppercase() else null
                        it[SalaryComponentsTable.pieceUnit] =
                            if (body.type == "PIECE") body.pieceUnit.trim().uppercase() else "ENTRY"
                        it[SalaryComponentsTable.effectiveFrom] = if (effectiveFrom < monthStart) monthStart else effectiveFrom
                        it[SalaryComponentsTable.effectiveTo] = effectiveTo
                        it[SalaryComponentsTable.periodYear] = periodYear
                        it[SalaryComponentsTable.periodMonth] = periodMonth
                        it[SalaryComponentsTable.sourceComponentId] = componentId
                        it[SalaryComponentsTable.renew] = body.type == "HOURLY" || body.type == "ROAD" || body.renew
                        it[SalaryComponentsTable.isActive] = body.isActive
                    }
                    newId
                } else {
                    SalaryComponentsTable.update({ SalaryComponentsTable.id eq componentId }) {
                        it[SalaryComponentsTable.userId] = userId
                        it[SalaryComponentsTable.type] = body.type
                        it[SalaryComponentsTable.amount] = body.amount
                        it[SalaryComponentsTable.projectId] = projectId
                        it[SalaryComponentsTable.subprojectId] = subprojectId
                        it[SalaryComponentsTable.ratePerHour] = body.ratePerHour
                        it[SalaryComponentsTable.ratePerUnit] = body.ratePerUnit
                        it[SalaryComponentsTable.description] = body.description
                        it[SalaryComponentsTable.commentFilter] =
                            if (body.type == "HOURLY" || body.type == "PIECE") body.commentFilter.trim() else ""
                        it[SalaryComponentsTable.workType] =
                            if (body.type == "HOURLY") body.workType?.uppercase() else null
                        it[SalaryComponentsTable.pieceUnit] =
                            if (body.type == "PIECE") body.pieceUnit.trim().uppercase() else "ENTRY"
                        it[SalaryComponentsTable.effectiveFrom] = effectiveFrom
                        it[SalaryComponentsTable.effectiveTo] = effectiveTo
                        it[SalaryComponentsTable.renew] = body.type == "HOURLY" || body.type == "ROAD" || body.renew
                        it[SalaryComponentsTable.isActive] = body.isActive
                    }
                    componentId
                }
            }

            call.respond(HttpStatusCode.OK, mapOf("id" to savedId.toString()))
        }

        // Рассчитать зарплату за период
        post("/calculate") {
            if (!call.checkPermission(Permission.PAYROLL, "create")) return@post
            val session = call.checkPayrollSession() ?: return@post
            val body = runCatching { call.receive<CalculateSalaryRequest>() }.getOrElse { return@post call.respond(HttpStatusCode.BadRequest, "Invalid JSON: ${it.message}") }
            if (!validPayrollPeriod(body.year, body.month)) return@post call.respond(HttpStatusCode.BadRequest, "Invalid payroll period")
            if (!body.withholdingAmount.isFinite() || body.withholdingAmount < 0.0 || !body.withholdingRepaymentAmount.isFinite() || body.withholdingRepaymentAmount < 0.0) return@post call.respond(HttpStatusCode.BadRequest, "Invalid withholding amount")

            val userId = runCatching { UUID.fromString(body.userId) }.getOrNull() ?: return@post call.respond(HttpStatusCode.BadRequest, "Invalid userId")
            val creatorId = session.userId
            val alreadyPaid = transaction {
                SalaryRecordsTable.selectAll()
                    .where {
                        (SalaryRecordsTable.userId eq userId) and
                            (SalaryRecordsTable.periodYear eq body.year) and
                            (SalaryRecordsTable.periodMonth eq body.month)
                    }
                    .limit(1)
                    .singleOrNull()
                    ?.get(SalaryRecordsTable.status)
                    ?.equals("paid", ignoreCase = true) == true
            }
            if (alreadyPaid) {
                return@post call.respond(
                    HttpStatusCode.Conflict,
                    "Paid salary cannot be recalculated"
                )
            }

            val breakdown = com.proles.server.services.SalaryCalculator.calculate(userId, body.year, body.month)
            val gross = breakdown.fixed + breakdown.piece + breakdown.road + breakdown.hourly + breakdown.bonus
            val availableBalance = transaction { currentEmployeeBalance(userId) }
            val repayment = body.withholdingRepaymentAmount.coerceAtMost(availableBalance.coerceAtLeast(0.0))
            val total = (gross - breakdown.penalty - body.withholdingAmount + repayment).coerceAtLeast(0.0)
            val response = transaction {
                val oldRecord = SalaryRecordsTable
                    .selectAll()
                    .where {
                        (SalaryRecordsTable.userId eq userId) and
                            (SalaryRecordsTable.periodYear eq body.year) and
                            (SalaryRecordsTable.periodMonth eq body.month)
                    }
                    .limit(1)
                    .singleOrNull()

                val recordId =
                    oldRecord?.get(SalaryRecordsTable.id)?.value
                        ?: UUID.randomUUID()

                if (oldRecord == null) {
                    SalaryRecordsTable.insert {
                        it[id] = recordId
                        it[SalaryRecordsTable.userId] = userId
                        it[periodYear] = body.year
                        it[periodMonth] = body.month
                        it[fixedAmount] = breakdown.fixed
                        it[pieceAmount] = breakdown.piece
                        it[roadAmount] = breakdown.road
                        it[hourlyAmount] = breakdown.hourly
                        it[bonusAmount] = breakdown.bonus
                        it[penaltyAmount] = breakdown.penalty
                        it[withholdingAmount] = body.withholdingAmount
                        it[withholdingRepaymentAmount] = repayment
                        it[grossAmount] = gross
                        it[totalAmount] = total
                        it[status] = "draft"
                        it[calculatedAt] = System.currentTimeMillis()
                        it[notes] = body.comment.trim()
                    }
                } else {
                    val oldStatus = oldRecord[SalaryRecordsTable.status].lowercase()
                    if (oldStatus == "paid") return@transaction null

                    val affected = SalaryRecordsTable.update({
                        (SalaryRecordsTable.id eq recordId) and
                            (SalaryRecordsTable.status eq oldStatus)
                    }) {
                        it[fixedAmount] = breakdown.fixed
                        it[pieceAmount] = breakdown.piece
                        it[roadAmount] = breakdown.road
                        it[hourlyAmount] = breakdown.hourly
                        it[bonusAmount] = breakdown.bonus
                        it[penaltyAmount] = breakdown.penalty
                        it[withholdingAmount] = body.withholdingAmount
                        it[withholdingRepaymentAmount] = repayment
                        it[grossAmount] = gross
                        it[totalAmount] = total
                        it[status] = "draft"
                        it[calculatedAt] = System.currentTimeMillis()
                        it[paidAt] = null
                        it[notes] = body.comment.trim()
                    }
                    if (affected == 0) return@transaction null

                    // Предварительный расчёт не изменяет фактический баланс удержаний.
                }

                // Удержания и погашения остаются в SalaryRecordsTable как предварительные
                // значения. В реальный ledger они попадут только при статусе paid.
                val balance = availableBalance

                val employeeName = UsersTable.selectAll()
                    .where { UsersTable.id eq userId }
                    .singleOrNull()
                    ?.get(UsersTable.name)
                    ?.ifBlank { "Сотрудник" }
                    ?: "Сотрудник"
                val calculatorName = UsersTable.selectAll()
                    .where { UsersTable.id eq creatorId }
                    .singleOrNull()
                    ?.get(UsersTable.name)
                    ?.ifBlank { "Пользователь" }
                    ?: "Пользователь"
                val calculatedAt = System.currentTimeMillis()

                val response = SalaryBreakdownResponse(
                    id = recordId.toString(),
                    fixed = breakdown.fixed,
                    piece = breakdown.piece,
                    road = breakdown.road,
                    hourly = breakdown.hourly,
                    bonus = breakdown.bonus,
                    penalty = breakdown.penalty,
                    withholding = body.withholdingAmount,
                    withholdingRepayment = repayment,
                    adjustmentComment = body.comment.trim(),
                    gross = gross,
                    total = total,
                    balance = availableBalance,
                    projectGroups = breakdown.projectGroups,
                    componentBreakdown = breakdown.componentBreakdown,
                    simpleComponents = breakdown.simpleComponents
                )

                PayrollCalculationHistoryTable.insert {
                    it[id] = UUID.randomUUID()
                    it[PayrollCalculationHistoryTable.salaryRecordId] = recordId
                    it[PayrollCalculationHistoryTable.employeeId] = userId
                    it[PayrollCalculationHistoryTable.employeeName] = employeeName
                    it[PayrollCalculationHistoryTable.calculatedById] = creatorId
                    it[PayrollCalculationHistoryTable.calculatedByName] = calculatorName
                    it[PayrollCalculationHistoryTable.periodYear] = body.year
                    it[PayrollCalculationHistoryTable.periodMonth] = body.month
                    it[PayrollCalculationHistoryTable.totalAmount] = total
                    it[PayrollCalculationHistoryTable.createdAt] = calculatedAt
                    it[PayrollCalculationHistoryTable.snapshotJson] = Json.encodeToString(response)
                }

                response
            }



            if (response == null) {
                return@post call.respond(
                    HttpStatusCode.Conflict,
                    "Salary was changed or paid while recalculation was running"
                )
            }

            call.respond(HttpStatusCode.Created, response)
        }

        // Получить все расчёты зарплат
        get("/records") {
            if (!call.checkPermission(Permission.PAYROLL, "view")) return@get
            val records = transaction {
                (SalaryRecordsTable innerJoin UsersTable)
                    .selectAll()
                    .orderBy(SalaryRecordsTable.periodYear to SortOrder.DESC, SalaryRecordsTable.periodMonth to SortOrder.DESC)
                    .map { row ->
                        PayrollRecordDto(
                            id = row[SalaryRecordsTable.id].value.toString(),
                            userId = row[SalaryRecordsTable.userId].value.toString(),
                            userName = row[UsersTable.name],
                            year = row[SalaryRecordsTable.periodYear],
                            month = row[SalaryRecordsTable.periodMonth],
                            fixed = row[SalaryRecordsTable.fixedAmount],
                            piece = row[SalaryRecordsTable.pieceAmount],
                            road = row[SalaryRecordsTable.roadAmount],
                            hourly = row[SalaryRecordsTable.hourlyAmount],
                            bonus = row[SalaryRecordsTable.bonusAmount],
                            penalty = row[SalaryRecordsTable.penaltyAmount],
                            withholding = row[SalaryRecordsTable.withholdingAmount],
                            withholdingRepayment = row[SalaryRecordsTable.withholdingRepaymentAmount],
                            gross = row[SalaryRecordsTable.grossAmount],
                            total = row[SalaryRecordsTable.totalAmount],
                            taxInclusiveCost = row[SalaryRecordsTable.taxInclusiveCost],
                            status = row[SalaryRecordsTable.status]
                        )
                    }
            }
            call.respond(HttpStatusCode.OK, records)
        }

        // Full audit log: one entry per successful calculation, including recalculations.
        get("/calculation-history") {
            if (!call.checkPermission(Permission.PAYROLL, "view")) return@get
            val history = transaction {
                PayrollCalculationHistoryTable.selectAll()
                    .orderBy(PayrollCalculationHistoryTable.createdAt to SortOrder.DESC)
                    .map { row ->
                        PayrollCalculationHistoryDto(
                            id = row[PayrollCalculationHistoryTable.id].value.toString(),
                            salaryRecordId = row[PayrollCalculationHistoryTable.salaryRecordId].toString(),
                            employeeId = row[PayrollCalculationHistoryTable.employeeId].toString(),
                            employeeName = row[PayrollCalculationHistoryTable.employeeName],
                            calculatedById = row[PayrollCalculationHistoryTable.calculatedById]?.toString(),
                            calculatedByName = row[PayrollCalculationHistoryTable.calculatedByName],
                            year = row[PayrollCalculationHistoryTable.periodYear],
                            month = row[PayrollCalculationHistoryTable.periodMonth],
                            total = row[PayrollCalculationHistoryTable.totalAmount],
                            createdAt = row[PayrollCalculationHistoryTable.createdAt],
                            snapshot = row[PayrollCalculationHistoryTable.snapshotJson]
                                .takeIf { it.isNotBlank() }
                                ?.let { snapshotJson ->
                                    runCatching { Json.decodeFromString<SalaryBreakdownResponse>(snapshotJson) }.getOrNull()
                                }
                        )
                    }
            }
            call.respond(HttpStatusCode.OK, history)
        }

        // Only a superadmin may remove an audit entry; this does not change the salary itself.
        delete("/calculation-history/{historyId}") {
            val session = call.checkPayrollSession() ?: return@delete
            if (!session.role.equals("superadmin", ignoreCase = true)) {
                return@delete call.respond(HttpStatusCode.Forbidden, "Only a superadmin can delete payroll history")
            }
            val historyId = runCatching {
                UUID.fromString(call.parameters["historyId"])
            }.getOrNull() ?: return@delete call.respond(HttpStatusCode.BadRequest, "Invalid historyId")

            val deleted = transaction {
                PayrollCalculationHistoryTable.deleteWhere {
                    PayrollCalculationHistoryTable.id eq historyId
                }
            }
            if (deleted == 0) {
                return@delete call.respond(HttpStatusCode.NotFound, "Payroll history entry not found")
            }
            call.respond(HttpStatusCode.NoContent)
        }

        // 📊 ЭКСПОРТ: агрегированные данные по всем сотрудникам за период
        get("/export") {
            if (!call.checkPermission(Permission.PAYROLL, "view")) return@get
            val yearParam = call.request.queryParameters["year"]
            val monthParam = call.request.queryParameters["month"]

            val year = yearParam?.toIntOrNull() ?: java.time.LocalDate.now().year
            val month = monthParam?.toIntOrNull() ?: java.time.LocalDate.now().monthValue

            if (!validPayrollPeriod(year, month)) {
                return@get call.respond(
                    HttpStatusCode.BadRequest,
                    "Invalid payroll period"
                )
            }

            val startDate = kotlinx.datetime.LocalDate(year, month, 1)
            val daysInMonth = java.time.YearMonth.of(year, month).lengthOfMonth()
            val endDate = kotlinx.datetime.LocalDate(year, month, daysInMonth)

            val exportData: List<PayrollExportEmployeeDto> = transaction {
                val users = UsersTable.selectAll()
                    .orderBy(UsersTable.lastName to SortOrder.ASC)
                    .toList()

                users.map { row ->
                    val userId = row[UsersTable.id].value
                    val userName = row[UsersTable.name]
                    val position = row[UsersTable.position] ?: ""
                    val role = row[UsersTable.role]

                    // Часы за месяц
                    val entries = TimeEntriesTable.selectAll()
                        .where {
                            (TimeEntriesTable.userId eq userId) and
                                    (TimeEntriesTable.date greaterEq startDate) and
                                    (TimeEntriesTable.date lessEq endDate)
                        }.toList()
                    val totalHours = entries.sumOf { it[TimeEntriesTable.hours].toDouble() }
                    val workDays = entries.map { it[TimeEntriesTable.date] }.distinct().size

                    // Расходы за месяц
                    val expenses = ExpensesTable.selectAll()
                        .where {
                            (ExpensesTable.userId eq userId) and
                                    (ExpensesTable.date greaterEq startDate) and
                                    (ExpensesTable.date lessEq endDate)
                        }.toList()
                    val totalExpenses = expenses.sumOf { it[ExpensesTable.amount] }
                    val expensesByCurrency: Map<String, Double> = expenses
                        .groupBy { it[ExpensesTable.currency] }
                        .mapValues { (_, list) -> list.sumOf { it[ExpensesTable.amount] } }

                    // Командировки
                    val trips = BusinessTripsTable.selectAll()
                        .where {
                            (BusinessTripsTable.userId eq userId) and
                                    (BusinessTripsTable.date greaterEq startDate) and
                                    (BusinessTripsTable.date lessEq endDate)
                        }.toList()

                    // Расчёт зарплаты
                    val breakdown = com.proles.server.services.SalaryCalculator.calculate(userId, year, month)

                    PayrollExportEmployeeDto(
                        userId = userId.toString(),
                        name = userName,
                        position = position,
                        role = role,
                        totalHours = totalHours,
                        workDays = workDays,
                        fixed = breakdown.fixed,
                        piece = breakdown.piece,
                        road = breakdown.road,
                        hourly = breakdown.hourly,
                        bonus = breakdown.bonus,
                        salaryTotal = breakdown.total,
                        expensesTotal = totalExpenses,
                        expensesByCurrency = expensesByCurrency,
                        tripsCount = trips.size
                    )
                }
            }


            // ✅ Типизированный ответ
            call.respond(HttpStatusCode.OK, PayrollExportResponse(
                year = year,
                month = month,
                generatedAt = System.currentTimeMillis(),
                employees = exportData
            ))
        }

        // Обновить статус (approved/paid)
        put("/records/{recordId}/status") {
            val session = call.checkPayrollSession() ?: return@put
            if (!call.checkPermission(Permission.PAYROLL, "edit")) return@put
            val recordId = runCatching {
                UUID.fromString(call.parameters["recordId"])
            }.getOrNull() ?: return@put call.respond(HttpStatusCode.BadRequest)

            val body = try { call.receive<Map<String, String>>() }
            catch (e: Exception) { return@put call.respond(HttpStatusCode.BadRequest) }

            val status = body["status"]
                ?.trim()
                ?.lowercase()
                ?: return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "status required"
                )

            if (status !in payrollStatuses) {
                return@put call.respond(
                    HttpStatusCode.BadRequest,
                    "Unsupported status"
                )
            }

            val updateResult = transaction {
                val record = SalaryRecordsTable
                    .selectAll()
                    .where { SalaryRecordsTable.id eq recordId }
                    .limit(1)
                    .singleOrNull()
                    ?: return@transaction null

                val currentStatus = record[SalaryRecordsTable.status].lowercase()
                val baseResult = PayrollStatusUpdateResult(
                    state = "",
                    employeeId = record[SalaryRecordsTable.userId].value,
                    year = record[SalaryRecordsTable.periodYear],
                    month = record[SalaryRecordsTable.periodMonth],
                    amount = record[SalaryRecordsTable.totalAmount]
                )

                if (status == currentStatus) {
                    return@transaction baseResult.copy(state = "unchanged")
                }
                if (status !in payrollStatusTransitions[currentStatus].orEmpty()) {
                    return@transaction baseResult.copy(state = "invalid")
                }

                val affected = SalaryRecordsTable.update({
                    (SalaryRecordsTable.id eq recordId) and
                        (SalaryRecordsTable.status eq currentStatus)
                }) {
                    it[SalaryRecordsTable.status] = status
                    it[paidAt] = if (status == "paid") {
                        System.currentTimeMillis()
                    } else {
                        null
                    }
                }
                if (affected == 0) {
                    return@transaction baseResult.copy(state = "conflict")
                }

                var confirmedAmount = record[SalaryRecordsTable.totalAmount]
                if (status == "paid") {
                    val employeeId = record[SalaryRecordsTable.userId].value
                    val balanceBeforePayout = currentEmployeeBalance(employeeId).coerceAtLeast(0.0)
                    val requestedRepayment = record[SalaryRecordsTable.withholdingRepaymentAmount]
                    val actualRepayment = requestedRepayment.coerceAtMost(balanceBeforePayout)
                    val withholding = record[SalaryRecordsTable.withholdingAmount]
                    val adjustedTotal = (
                        record[SalaryRecordsTable.grossAmount] -
                            record[SalaryRecordsTable.penaltyAmount] -
                            withholding +
                            actualRepayment
                        ).coerceAtLeast(0.0)
                    val note = record[SalaryRecordsTable.notes]
                    val now = System.currentTimeMillis()

                    // Проводим изменения баланса только вместе с подтверждением выплаты.
                    // Уникальные ключи не позволяют повторно применить одну операцию.
                    if (withholding > 0.0) {
                        val key = "salary:$recordId:payout:withholding"
                        val exists = EmployeeBalanceTransactionsTable.selectAll()
                            .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                            .limit(1)
                            .any()
                        if (!exists) {
                            EmployeeBalanceTransactionsTable.insert {
                                it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                                it[EmployeeBalanceTransactionsTable.userId] = employeeId
                                it[EmployeeBalanceTransactionsTable.salaryRecordId] = recordId
                                it[EmployeeBalanceTransactionsTable.transactionType] = "WITHHOLDING"
                                it[EmployeeBalanceTransactionsTable.amount] = withholding.toBigDecimal()
                                it[EmployeeBalanceTransactionsTable.comment] =
                                    note.ifBlank { "Удержание за ${record[SalaryRecordsTable.periodMonth]}.${record[SalaryRecordsTable.periodYear]}" }
                                it[EmployeeBalanceTransactionsTable.createdBy] = session.userId
                                it[EmployeeBalanceTransactionsTable.createdAt] = now
                                it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                            }
                        }
                    }

                    if (actualRepayment > 0.0) {
                        val key = "salary:$recordId:payout:repayment"
                        val exists = EmployeeBalanceTransactionsTable.selectAll()
                            .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                            .limit(1)
                            .any()
                        if (!exists) {
                            EmployeeBalanceTransactionsTable.insert {
                                it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                                it[EmployeeBalanceTransactionsTable.userId] = employeeId
                                it[EmployeeBalanceTransactionsTable.salaryRecordId] = recordId
                                it[EmployeeBalanceTransactionsTable.transactionType] = "REPAYMENT"
                                it[EmployeeBalanceTransactionsTable.amount] = actualRepayment.toBigDecimal()
                                it[EmployeeBalanceTransactionsTable.comment] =
                                    note.ifBlank { "Погашение удержания за ${record[SalaryRecordsTable.periodMonth]}.${record[SalaryRecordsTable.periodYear]}" }
                                it[EmployeeBalanceTransactionsTable.createdBy] = session.userId
                                it[EmployeeBalanceTransactionsTable.createdAt] = now + 1
                                it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                            }
                        }
                    }

                    if (actualRepayment != requestedRepayment) {
                        SalaryRecordsTable.update({ SalaryRecordsTable.id eq recordId }) {
                            it[SalaryRecordsTable.withholdingRepaymentAmount] = actualRepayment
                            it[SalaryRecordsTable.totalAmount] = adjustedTotal
                        }
                    }
                    confirmedAmount = adjustedTotal
                }

                baseResult.copy(state = "updated", amount = confirmedAmount)
            } ?: return@put call.respond(
                HttpStatusCode.NotFound,
                "Salary record not found"
            )

            when (updateResult.state) {
                "unchanged" -> return@put call.respond(HttpStatusCode.OK)
                "invalid" -> return@put call.respond(
                    HttpStatusCode.Conflict,
                    "Invalid payroll status transition"
                )
                "conflict" -> return@put call.respond(
                    HttpStatusCode.Conflict,
                    "Salary record was changed by another request"
                )
            }

            // Уведомление запускается только после успешной отметки выплаты.
            if (status == "paid") {
                NotificationService.notifyUsers(
                    targetUserIds = listOf(updateResult.employeeId),
                    senderUserId = session.userId,
                    type = "PAYROLL_UPDATED",
                    title = "💰 Зарплата выплачена",
                    message = "Зарплата за ${updateResult.month}.${updateResult.year} выплачена. Сумма: ${"%.2f".format(updateResult.amount)}",
                    payload = "{\"salaryRecordId\":\"$recordId\",\"year\":${updateResult.year},\"month\":${updateResult.month},\"status\":\"paid\",\"amount\":${updateResult.amount}}",
                    preferenceKey = "payroll"
                )
            }

            call.respond(HttpStatusCode.OK)
        }
    }
}