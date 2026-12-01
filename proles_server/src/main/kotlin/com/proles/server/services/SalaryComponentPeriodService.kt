package com.proles.server.services

import com.proles.server.data.SalaryComponentsTable
import kotlinx.datetime.LocalDate
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.time.YearMonth
import java.util.UUID

/**
 * Materializes month-specific snapshots of salary components.
 * Existing rows with NULL period remain legacy continuous components.
 */
object SalaryComponentPeriodService {
    fun ensureMonth(userId: UUID, year: Int, month: Int) {
        require(month in 1..12) { "Month must be 1..12" }
        transaction { ensureMonthInTransaction(userId, year, month) }
    }

    fun copyMissingFromPrevious(userId: UUID, year: Int, month: Int): Int {
        require(month in 1..12) { "Month must be 1..12" }
        return transaction {
            ensureMonthInTransaction(userId, year, month)
            val target = YearMonth.of(year, month)
            val previous = target.minusMonths(1)
            val previousRows = SalaryComponentsTable.selectAll()
                .where {
                    (SalaryComponentsTable.userId eq userId) and
                        (SalaryComponentsTable.periodYear eq previous.year) and
                        (SalaryComponentsTable.periodMonth eq previous.monthValue) and
                        (SalaryComponentsTable.isActive eq true)
                }
                .toList()

            var copied = 0
            previousRows.forEach { source ->
                val type = source[SalaryComponentsTable.type]
                val renew = source[SalaryComponentsTable.renew]
                // HOURLY and explicitly renewable components are already continued automatically.
                if (type == "HOURLY" || renew) return@forEach
                val targetMonthStart = LocalDate(year, month, 1)
                val effectiveTo = source[SalaryComponentsTable.effectiveTo]
                if (effectiveTo != null && effectiveTo < targetMonthStart) return@forEach

                val sourceId = source[SalaryComponentsTable.id].value
                val exists = SalaryComponentsTable.selectAll()
                    .where {
                        (SalaryComponentsTable.userId eq userId) and
                            (SalaryComponentsTable.sourceComponentId eq sourceId) and
                            (SalaryComponentsTable.periodYear eq year) and
                            (SalaryComponentsTable.periodMonth eq month)
                    }
                    .limit(1)
                    .any()
                if (exists) return@forEach

                insertCopy(source, year, month, sourceId)
                copied += 1
            }
            copied
        }
    }

    private fun ensureMonthInTransaction(userId: UUID, year: Int, month: Int) {
        val target = YearMonth.of(year, month)
        val allRows = SalaryComponentsTable.selectAll()
            .where { SalaryComponentsTable.userId eq userId }
            .toList()
        val legacyIds = allRows
            .filter { it[SalaryComponentsTable.periodYear] == null && it[SalaryComponentsTable.periodMonth] == null }
            .map { it[SalaryComponentsTable.id].value }
            .toSet()
        val rowsById = allRows.associateBy { it[SalaryComponentsTable.id].value }
        // A manually copied one-off component becomes a new renewal root if the user
        // later enables "renew" on that month-specific version.
        val roots = allRows.filter { row ->
            val periodYear = row[SalaryComponentsTable.periodYear]
            val periodMonth = row[SalaryComponentsTable.periodMonth]
            val sourceId = row[SalaryComponentsTable.sourceComponentId]
            val parent = sourceId?.let { rowsById[it] }
            val parentShouldContinue = parent != null &&
                parent[SalaryComponentsTable.isActive] &&
                (parent[SalaryComponentsTable.type] == "HOURLY" || parent[SalaryComponentsTable.renew])
            val parentEnd = parent?.get(SalaryComponentsTable.effectiveTo)
            val childStart = row[SalaryComponentsTable.effectiveFrom]
            val parentEndedBeforeChild = parentEnd != null && parentEnd < childStart
            periodYear != null && periodMonth != null && (
                sourceId == null ||
                    (sourceId != null && sourceId in legacyIds) ||
                    parent == null ||
                    !parentShouldContinue ||
                    parentEndedBeforeChild
                )
        }

        roots.forEach { root ->
            var current = root
            var currentPeriod = YearMonth.of(
                root[SalaryComponentsTable.periodYear]!!,
                root[SalaryComponentsTable.periodMonth]!!
            )
            if (currentPeriod >= target) return@forEach

            while (currentPeriod < target) {
                if (!current[SalaryComponentsTable.isActive]) break
                val type = current[SalaryComponentsTable.type]
                if (type != "HOURLY" && !current[SalaryComponentsTable.renew]) break

                val next = currentPeriod.plusMonths(1)
                val nextMonthStart = LocalDate(next.year, next.monthValue, 1)
                val effectiveTo = current[SalaryComponentsTable.effectiveTo]
                if (effectiveTo != null && effectiveTo < nextMonthStart) break
                val sourceId = current[SalaryComponentsTable.id].value
                val existing = SalaryComponentsTable.selectAll()
                    .where {
                        (SalaryComponentsTable.userId eq userId) and
                            (SalaryComponentsTable.sourceComponentId eq sourceId) and
                            (SalaryComponentsTable.periodYear eq next.year) and
                            (SalaryComponentsTable.periodMonth eq next.monthValue)
                    }
                    .limit(1)
                    .singleOrNull()

                current = existing ?: insertCopy(
                    current,
                    next.year,
                    next.monthValue,
                    sourceId
                )
                currentPeriod = next
            }
        }
    }

    private fun insertCopy(
        source: ResultRow,
        year: Int,
        month: Int,
        sourceId: UUID
    ): ResultRow {
        val id = UUID.randomUUID()
        SalaryComponentsTable.insert {
            it[SalaryComponentsTable.id] = id
            it[SalaryComponentsTable.userId] = source[SalaryComponentsTable.userId]
            it[SalaryComponentsTable.type] = source[SalaryComponentsTable.type]
            it[SalaryComponentsTable.amount] = source[SalaryComponentsTable.amount]
            it[SalaryComponentsTable.projectId] = source[SalaryComponentsTable.projectId]
            it[SalaryComponentsTable.subprojectId] = source[SalaryComponentsTable.subprojectId]
            it[SalaryComponentsTable.ratePerHour] = source[SalaryComponentsTable.ratePerHour]
            it[SalaryComponentsTable.ratePerUnit] = source[SalaryComponentsTable.ratePerUnit]
            it[SalaryComponentsTable.description] = source[SalaryComponentsTable.description]
            it[SalaryComponentsTable.effectiveFrom] = LocalDate(year, month, 1)
            it[SalaryComponentsTable.effectiveTo] = source[SalaryComponentsTable.effectiveTo]
            it[SalaryComponentsTable.periodYear] = year
            it[SalaryComponentsTable.periodMonth] = month
            it[SalaryComponentsTable.sourceComponentId] = sourceId
            it[SalaryComponentsTable.renew] = source[SalaryComponentsTable.renew]
            it[SalaryComponentsTable.isActive] = true
        }
        return SalaryComponentsTable.selectAll()
            .where { SalaryComponentsTable.id eq id }
            .single()
    }
}
