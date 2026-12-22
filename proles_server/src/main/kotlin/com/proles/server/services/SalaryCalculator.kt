package com.proles.server.services

import com.proles.server.data.*
import com.proles.server.model.PayrollComponentBreakdownDto
import com.proles.server.model.PayrollHourEntryDto
import com.proles.server.model.PayrollProjectGroupDto
import com.proles.server.model.PayrollSimpleComponentDto
import com.proles.server.model.PayrollSubprojectGroupDto
import kotlinx.datetime.LocalDate
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID

/**
 * Единая серверная модель расчёта зарплаты за календарный месяц.
 *
 * Почасовые и сдельные компоненты используют единое распределение рабочих записей:
 * подпроект -> проект -> общий компонент. На первом найденном уровне выбирается
 * только один тип начисления: при наличии PIECE запись относится к сдельной части,
 * иначе применяется HOURLY. Поэтому одни и те же часы не могут попасть в обе части.
 */
object SalaryCalculator {
    data class SalaryBreakdown(
        val fixed: Double,
        val piece: Double,
        val road: Double,
        val hourly: Double,
        val bonus: Double,
        val penalty: Double,
        val total: Double,
        val projectGroups: List<PayrollProjectGroupDto> = emptyList(),
        val componentBreakdown: List<PayrollComponentBreakdownDto> = emptyList(),
        val simpleComponents: List<PayrollSimpleComponentDto> = emptyList()
    )

    private data class ComponentBreakdownKey(
        val componentId: UUID,
        val projectId: UUID,
        val subprojectId: UUID?
    )

    private data class ComponentBreakdownAccumulator(
        val componentId: UUID,
        val type: String,
        val projectId: UUID,
        val projectName: String,
        val subprojectId: UUID?,
        val subprojectName: String,
        val scope: String,
        val description: String,
        val rate: Double,
        val unit: String,
        val requiredUnits: Double,
        val dayDates: MutableSet<LocalDate> = linkedSetOf(),
        var hours: Double = 0.0,
        var units: Double = 0.0,
        var amount: Double = 0.0,
        var completionUnits: Double = 0.0,
        var isCompleted: Boolean = true
    )

    fun calculate(userId: UUID, year: Int, month: Int): SalaryBreakdown {
        require(month in 1..12) { "Month must be 1..12" }

        SalaryComponentPeriodService.ensureMonth(userId, year, month)

        return transaction {
            val startDate = LocalDate(year, month, 1)
            val daysInMonth = java.time.YearMonth.of(year, month).lengthOfMonth()
            val endDate = LocalDate(year, month, daysInMonth)

            val components = SalaryComponentsTable.selectAll()
                .where {
                    (SalaryComponentsTable.userId eq userId) and
                        (SalaryComponentsTable.isActive eq true)
                }
                .toList()
                .filter { row ->
                    val componentYear = row[SalaryComponentsTable.periodYear]
                    val componentMonth = row[SalaryComponentsTable.periodMonth]
                    val belongsToMonth = if (componentYear == null && componentMonth == null) {
                        SalaryComponentPeriodService.legacyComponentApplies(
                            row[SalaryComponentsTable.type],
                            year,
                            month
                        )
                    } else {
                        componentYear == year && componentMonth == month
                    }
                    val effectiveFrom = row[SalaryComponentsTable.effectiveFrom]
                    val effectiveTo = row[SalaryComponentsTable.effectiveTo]
                    belongsToMonth && effectiveFrom <= endDate &&
                        (effectiveTo == null || effectiveTo >= startDate)
                }
                .sortedWith(
                    compareBy<ResultRow> { it[SalaryComponentsTable.type] }
                        .thenBy { it[SalaryComponentsTable.id].value.toString() }
                )

            val fixed = components
                .filter { it[SalaryComponentsTable.type] == "FIXED" }
                .sumOf { it[SalaryComponentsTable.amount] }

            val bonus = components
                .filter { it[SalaryComponentsTable.type] == "BONUS" }
                .sumOf { it[SalaryComponentsTable.amount] }

            val penalty = components
                .filter { it[SalaryComponentsTable.type] == "PENALTY" }
                .sumOf { it[SalaryComponentsTable.amount] }

            // New-style PIECE components are fixed project/subproject bonuses.
            // Legacy ENTRY/DAY rows keep their historical time-based calculation below.
            val fixedPieceComponents = components.filter {
                it[SalaryComponentsTable.type] == "PIECE" &&
                    it[SalaryComponentsTable.pieceUnit].uppercase() == "FIXED"
            }

            val periodEntries = TimeEntriesTable.selectAll()
                .where {
                    (TimeEntriesTable.userId eq userId) and
                        (TimeEntriesTable.date greaterEq startDate) and
                        (TimeEntriesTable.date lessEq endDate) and
                        (TimeEntriesTable.hours greater 0f)
                }
                .toList()
                .sortedWith(
                    compareBy<ResultRow> { it[TimeEntriesTable.date] }
                        .thenBy { it[TimeEntriesTable.id].value.toString() }
                )

            // Не используем некорректно настроенные ставки при выборе уровня:
            // компонент без положительной ставки не должен блокировать fallback.
            val timeComponents = components.filter { component ->
                when (component[SalaryComponentsTable.type]) {
                    "PIECE" -> component[SalaryComponentsTable.pieceUnit].uppercase() != "FIXED" &&
                        (component[SalaryComponentsTable.ratePerUnit] ?: 0.0) > 0.0
                    "HOURLY" -> (component[SalaryComponentsTable.ratePerHour] ?: 0.0) > 0.0
                    "ROAD" -> component[SalaryComponentsTable.amount] > 0.0
                    else -> false
                }
            }

            // Resolve comment-filtered components before ordinary fallback rates.
            // Scope precedence stays subproject -> project -> general; within one scope,
            // the first component in the UI/API list wins when several filters match.
            fun applicableComponents(entry: ResultRow): List<ResultRow> {
                val projectId = entry[TimeEntriesTable.projectId].value
                val subprojectId = entry[TimeEntriesTable.subprojectId]?.value
                val entryDate = entry[TimeEntriesTable.date]
                val comment = entry[TimeEntriesTable.comment].orEmpty()
                val isRoadEntry = entry[TimeEntriesTable.isRoad]
                val entryWorkType = entry[TimeEntriesTable.workType]?.uppercase()
                val entryCountry = entry[TimeEntriesTable.country].trim().uppercase()
                val montageSubtype = when (entryCountry) {
                    "RF", "RU", "РФ" -> "SHOREMONTAGE_RF"
                    "BY", "RB", "РБ" -> "SHOREMONTAGE_RB"
                    else -> null
                }

                val applicableForDate = timeComponents.filter { component ->
                    val from = component[SalaryComponentsTable.effectiveFrom]
                    val to = component[SalaryComponentsTable.effectiveTo]
                    val componentType = component[SalaryComponentsTable.type]
                    val workTypeMatches = when {
                        isRoadEntry -> componentType == "ROAD"
                        componentType == "ROAD" -> false
                        componentType == "PIECE" -> true
                        componentType == "HOURLY" -> {
                            val configuredType = component[SalaryComponentsTable.workType]?.uppercase()
                            when (configuredType) {
                                null, "" -> true // Legacy hourly components remain a fallback.
                                "PRODUCTION" -> entryWorkType == "PRODUCTION"
                                "SHOREMONTAGE_RF" -> entryWorkType == "SHOREMONTAGE" && montageSubtype == "SHOREMONTAGE_RF"
                                "SHOREMONTAGE_RB" -> entryWorkType == "SHOREMONTAGE" && montageSubtype == "SHOREMONTAGE_RB"
                                else -> false
                            }
                        }
                        else -> false
                    }
                    workTypeMatches && from <= entryDate && (to == null || to >= entryDate)
                }

                val scopes = buildList {
                    if (subprojectId != null) {
                        add(applicableForDate.filter { component ->
                            component[SalaryComponentsTable.projectId]?.value == projectId &&
                                component[SalaryComponentsTable.subprojectId]?.value == subprojectId
                        })
                    }
                    add(applicableForDate.filter { component ->
                        component[SalaryComponentsTable.projectId]?.value == projectId &&
                            component[SalaryComponentsTable.subprojectId] == null
                    })
                    add(applicableForDate.filter { component ->
                        component[SalaryComponentsTable.projectId] == null &&
                            component[SalaryComponentsTable.subprojectId] == null
                    })
                }.filter { it.isNotEmpty() }

                fun filterTerms(component: ResultRow): List<String> =
                    component[SalaryComponentsTable.commentFilter]
                        .split(',', ';', '\n', '\r')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }

                for (scopeComponents in scopes) {
                    // When a specific hourly subtype is configured at this scope, it takes
                    // precedence over legacy untyped hourly components.
                    val typedHourly = scopeComponents.any {
                        it[SalaryComponentsTable.type] == "HOURLY" &&
                            !it[SalaryComponentsTable.workType].isNullOrBlank()
                    }
                    val effectiveScope = if (typedHourly) {
                        scopeComponents.filterNot {
                            it[SalaryComponentsTable.type] == "HOURLY" &&
                                it[SalaryComponentsTable.workType].isNullOrBlank()
                        }
                    } else scopeComponents

                    if (isRoadEntry) {
                        val roadComponents = effectiveScope.filter {
                            it[SalaryComponentsTable.type] == "ROAD"
                        }
                        if (roadComponents.isNotEmpty()) return roadComponents
                        // A non-road component at this scope must not block a broader ROAD component.
                        continue
                    }

                    val firstMatch = effectiveScope.firstOrNull { component ->
                        filterTerms(component).any { keyword ->
                            comment.contains(keyword, ignoreCase = true)
                        }
                    }
                    if (firstMatch != null) return listOf(firstMatch)

                    val ordinaryComponents = effectiveScope.filter {
                        filterTerms(it).isEmpty()
                    }
                    if (ordinaryComponents.isNotEmpty()) return ordinaryComponents
                }

                return emptyList()
            }

            val projectNames = mutableMapOf<UUID, String>()
            val subprojectNames = mutableMapOf<UUID, String>()

            fun resolveProjectName(entry: ResultRow, projectId: UUID): String {
                val fromEntry = entry[TimeEntriesTable.projectName].trim()
                if (fromEntry.isNotBlank()) return fromEntry
                return projectNames.getOrPut(projectId) {
                    ProjectsTable.selectAll()
                        .where { ProjectsTable.id eq projectId }
                        .limit(1)
                        .singleOrNull()
                        ?.get(ProjectsTable.name)
                        .orEmpty()
                        .ifBlank { "Без проекта" }
                }
            }

            fun resolveSubprojectName(subprojectId: UUID?): String {
                if (subprojectId == null) return ""
                return subprojectNames.getOrPut(subprojectId) {
                    SubprojectsTable.selectAll()
                        .where { SubprojectsTable.id eq subprojectId }
                        .limit(1)
                        .singleOrNull()
                        ?.get(SubprojectsTable.name)
                        .orEmpty()
                }
            }

            val hourlyLines = mutableListOf<PayrollHourEntryDto>()
            val componentAccumulators =
                linkedMapOf<ComponentBreakdownKey, ComponentBreakdownAccumulator>()
            // A general day-based component counts each calendar date once across all projects.
            // Keep a per-project owner for allocating each day's rate without moving hours between projects.
            val generalDayOwners = mutableMapOf<Pair<UUID, LocalDate>, ComponentBreakdownKey>()
            val generalDayCounts = mutableMapOf<UUID, MutableSet<LocalDate>>()

            periodEntries.forEach { entry ->
                val applicable = applicableComponents(entry)
                if (applicable.isEmpty()) return@forEach

                val entryHours = entry[TimeEntriesTable.hours].toDouble()
                val projectId = entry[TimeEntriesTable.projectId].value
                val subprojectId = entry[TimeEntriesTable.subprojectId]?.value
                val projectName = resolveProjectName(entry, projectId)
                val subprojectName = resolveSubprojectName(subprojectId)

                // При одинаковом уровне сдельная ставка забирает запись целиком:
                // её часы не дублируются в почасовой части.
                val pieceComponents = applicable.filter {
                    it[SalaryComponentsTable.type] == "PIECE"
                }

                val selectedComponents = when {
                    applicable.any { it[SalaryComponentsTable.type] == "ROAD" } ->
                        applicable.filter { it[SalaryComponentsTable.type] == "ROAD" }
                    pieceComponents.isNotEmpty() -> pieceComponents
                    else -> applicable.filter { it[SalaryComponentsTable.type] == "HOURLY" }
                }

                selectedComponents.forEach componentLoop@ { component ->
                    val type = component[SalaryComponentsTable.type]
                    val componentId = component[SalaryComponentsTable.id].value
                    val rate = when (type) {
                        "PIECE" -> component[SalaryComponentsTable.ratePerUnit] ?: 0.0
                        "ROAD" -> component[SalaryComponentsTable.amount]
                        else -> component[SalaryComponentsTable.ratePerHour] ?: 0.0
                    }
                    if (rate <= 0.0) return@componentLoop

                    val scope = when {
                        component[SalaryComponentsTable.subprojectId] != null -> "SUBPROJECT"
                        component[SalaryComponentsTable.projectId] != null -> "PROJECT"
                        else -> "GENERAL"
                    }
                    val unit = when (type) {
                        "PIECE" -> component[SalaryComponentsTable.pieceUnit].uppercase()
                        "ROAD" -> "DAY"
                        else -> "HOUR"
                    }
                    val requiredUnits = if (type == "PIECE") {
                        component[SalaryComponentsTable.amount]
                    } else {
                        0.0
                    }

                    val key = when {
                        type == "ROAD" && scope != "SUBPROJECT" ->
                            ComponentBreakdownKey(componentId, projectId, null)
                        type == "ROAD" ->
                            ComponentBreakdownKey(componentId, projectId, subprojectId)
                        type == "PIECE" && unit == "DAY" && scope == "PROJECT" ->
                            ComponentBreakdownKey(componentId, projectId, null)
                        type == "PIECE" && unit == "DAY" && scope == "GENERAL" ->
                            ComponentBreakdownKey(componentId, projectId, null)
                        else -> ComponentBreakdownKey(componentId, projectId, subprojectId)
                    }
                    val keySubprojectName = if (key.subprojectId == subprojectId) subprojectName else ""
                    val accumulator = componentAccumulators.getOrPut(key) {
                        ComponentBreakdownAccumulator(
                            componentId = componentId,
                            type = type,
                            projectId = key.projectId,
                            projectName = projectName,
                            subprojectId = key.subprojectId,
                            subprojectName = keySubprojectName,
                            scope = scope,
                            description = component[SalaryComponentsTable.description],
                            rate = rate,
                            unit = unit,
                            requiredUnits = requiredUnits
                        )
                    }

                    accumulator.hours += entryHours
                    if (type == "ROAD" || (type == "PIECE" && unit == "DAY")) {
                        val entryDate = entry[TimeEntriesTable.date]
                        if (scope == "GENERAL") {
                            generalDayCounts.getOrPut(componentId) { linkedSetOf() }.add(entryDate)
                            val ownerKey = generalDayOwners.getOrPut(componentId to entryDate) { key }
                            if (ownerKey == key) accumulator.dayDates.add(entryDate)
                        } else {
                            accumulator.dayDates.add(entryDate)
                        }
                    } else if (type == "PIECE") {
                        // Existing ENTRY units continue to count one unit per time entry.
                        accumulator.units += 1.0
                    } else {
                        accumulator.amount += entryHours * rate
                    }
                }

                if (selectedComponents.any { it[SalaryComponentsTable.type] == "HOURLY" }) {
                    val hourlyRate = selectedComponents.sumOf {
                        it[SalaryComponentsTable.ratePerHour] ?: 0.0
                    }
                    if (hourlyRate > 0.0) {
                        hourlyLines += PayrollHourEntryDto(
                            id = entry[TimeEntriesTable.id].value.toString(),
                            date = entry[TimeEntriesTable.date].toString(),
                            hours = entryHours,
                            hourlyCost = hourlyRate,
                            amount = entryHours * hourlyRate,
                            comment = entry[TimeEntriesTable.comment].orEmpty(),
                            workType = when (entry[TimeEntriesTable.workType]?.uppercase()) {
                                "SHOREMONTAGE" -> when (entry[TimeEntriesTable.country].trim().uppercase()) {
                                    "RF", "RU", "РФ" -> "SHOREMONTAGE_RF"
                                    "BY", "RB", "РБ" -> "SHOREMONTAGE_RB"
                                    else -> "SHOREMONTAGE"
                                }
                                "PRODUCTION" -> "PRODUCTION"
                                else -> null
                            }
                        )
                    }
                }
            }

            componentAccumulators.values
                .filter { it.type == "PIECE" || it.type == "ROAD" }
                .forEach { line ->
                    if (line.type == "ROAD") {
                        line.units = line.dayDates.size.toDouble()
                        line.completionUnits = line.units
                        line.isCompleted = true
                        line.amount = line.units * line.rate
                    } else if (line.unit == "DAY") {
                        line.units = line.dayDates.size.toDouble()
                        val countedDays = if (line.scope == "GENERAL") {
                            generalDayCounts[line.componentId]?.size?.toDouble() ?: 0.0
                        } else {
                            line.units
                        }
                        line.completionUnits = countedDays
                        line.isCompleted = countedDays >= line.requiredUnits
                        line.amount = if (line.isCompleted) line.units * line.rate else 0.0
                    } else {
                        line.completionUnits = line.units
                        line.amount = line.units * line.rate
                    }
                }

            val piece = fixedPieceComponents.sumOf { it[SalaryComponentsTable.amount] } +
                componentAccumulators.values
                    .filter { it.type == "PIECE" }
                    .sumOf { it.amount }

            val road = componentAccumulators.values
                .filter { it.type == "ROAD" }
                .sumOf { it.amount }

            val fixedPieceBreakdown = fixedPieceComponents.map { component ->
                val projectId = component[SalaryComponentsTable.projectId]?.value
                val subprojectId = component[SalaryComponentsTable.subprojectId]?.value
                val amount = component[SalaryComponentsTable.amount]
                val projectName = projectId?.let { id ->
                    projectNames.getOrPut(id) {
                        ProjectsTable.selectAll()
                            .where { ProjectsTable.id eq id }
                            .limit(1)
                            .singleOrNull()
                            ?.get(ProjectsTable.name)
                            .orEmpty()
                            .ifBlank { "Проект" }
                    }
                } ?: "Без проекта"

                PayrollComponentBreakdownDto(
                    componentId = component[SalaryComponentsTable.id].value.toString(),
                    type = "PIECE",
                    projectId = projectId?.toString() ?: UUID(0L, 0L).toString(),
                    projectName = projectName,
                    subprojectId = subprojectId?.toString(),
                    subprojectName = resolveSubprojectName(subprojectId),
                    description = component[SalaryComponentsTable.description],
                    scope = when {
                        subprojectId != null -> "SUBPROJECT"
                        projectId != null -> "PROJECT"
                        else -> "GENERAL"
                    },
                    hours = 0.0,
                    units = 1.0,
                    rate = amount,
                    amount = amount,
                    unit = "FIXED",
                    requiredUnits = 0.0,
                    completionUnits = 1.0,
                    isCompleted = true
                )
            }

            val componentBreakdown = (fixedPieceBreakdown + componentAccumulators.values
                .map { line ->
                    PayrollComponentBreakdownDto(
                        componentId = line.componentId.toString(),
                        type = line.type,
                        projectId = line.projectId.toString(),
                        projectName = line.projectName,
                        subprojectId = line.subprojectId?.toString(),
                        subprojectName = line.subprojectName,
                        scope = line.scope,
                        description = line.description,
                        hours = line.hours,
                        units = line.units,
                        rate = line.rate,
                        amount = line.amount,
                        unit = line.unit,
                        requiredUnits = line.requiredUnits,
                        completionUnits = line.completionUnits,
                        isCompleted = line.isCompleted
                    )
                }
                .sortedWith(
                    compareBy<PayrollComponentBreakdownDto> { it.projectName }
                        .thenBy { it.subprojectName }
                        .thenBy { it.type }
                ))

            val simpleComponents = components
                .filter { it[SalaryComponentsTable.type] in setOf("FIXED", "BONUS", "PENALTY") }
                .map { component ->
                    val projectId = component[SalaryComponentsTable.projectId]?.value
                    val projectName = projectId?.let { id ->
                        projectNames.getOrPut(id) {
                            ProjectsTable.selectAll()
                                .where { ProjectsTable.id eq id }
                                .limit(1)
                                .singleOrNull()
                                ?.get(ProjectsTable.name)
                                .orEmpty()
                                .ifBlank { "Проект" }
                        }
                    } ?: "Без проекта"
                    val subprojectId = component[SalaryComponentsTable.subprojectId]?.value
                    PayrollSimpleComponentDto(
                        componentId = component[SalaryComponentsTable.id].value.toString(),
                        type = component[SalaryComponentsTable.type],
                        amount = component[SalaryComponentsTable.amount],
                        description = component[SalaryComponentsTable.description],
                        projectName = projectName,
                        subprojectName = resolveSubprojectName(subprojectId)
                    )
                }

            // Сохраняем прежний hourly-only формат для экранов и экспортов,
            // которые используют projectGroups как пояснение почасовой части.
            val hourlyLineById = hourlyLines.associateBy { it.id }

            val groupsByProject = periodEntries
                .mapNotNull { entry ->
                    hourlyLineById[entry[TimeEntriesTable.id].value.toString()]
                        ?.let { line -> entry to line }
                }
                .groupBy { it.first[TimeEntriesTable.projectId].value }

            val projectGroups = groupsByProject.map { (projectId, pairs) ->
                val firstEntry = pairs.first().first
                val projectName = resolveProjectName(firstEntry, projectId)

                val subGroups = pairs
                    .filter { it.first[TimeEntriesTable.subprojectId] != null }
                    .groupBy { it.first[TimeEntriesTable.subprojectId]!!.value }
                    .map { (subprojectId, subPairs) ->
                        val subprojectName = resolveSubprojectName(subprojectId)
                        val lines = subPairs.map { it.second }
                        PayrollSubprojectGroupDto(
                            subprojectId = subprojectId.toString(),
                            subprojectName = subprojectName,
                            hours = lines.sumOf { it.hours },
                            amount = lines.sumOf { it.amount },
                            entries = lines
                        )
                    }

                val linesWithoutSubproject = pairs
                    .filter { it.first[TimeEntriesTable.subprojectId] == null }
                    .map { it.second }

                PayrollProjectGroupDto(
                    projectId = projectId.toString(),
                    projectName = projectName,
                    hours = pairs.sumOf { it.second.hours },
                    amount = pairs.sumOf { it.second.amount },
                    subprojects = subGroups,
                    entriesWithoutSubproject = linesWithoutSubproject
                )
            }.sortedBy { it.projectName }

            val hourly = hourlyLines.sumOf { it.amount }

            SalaryBreakdown(
                fixed = fixed,
                piece = piece,
                road = road,
                hourly = hourly,
                bonus = bonus,
                penalty = penalty,
                total = fixed + piece + road + hourly + bonus - penalty,
                projectGroups = projectGroups,
                componentBreakdown = componentBreakdown,
                simpleComponents = simpleComponents
            )
        }
    }
}
