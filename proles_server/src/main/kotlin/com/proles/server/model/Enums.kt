package com.proles.server.model

enum class UserRole(val code: String) {
    SUPER_ADMIN("super-admin"),
    ADMIN("admin"),
    DIRECTOR("director"),
    LOGIST("logist"),
    TECH("tech"),
    OFFICE("office"),
    EMPLOYEE("employee");

    companion object {
        fun fromCode(code: String): UserRole {
            val normalized = code.trim().lowercase()
            return entries.find { it.code == normalized } ?: EMPLOYEE
        }
    }

    fun isTechnicalDepartment(): Boolean =
        this == EMPLOYEE || this == TECH

    fun canViewDirectorExpenses(): Boolean =
        this == SUPER_ADMIN || this == ADMIN || this == DIRECTOR
}

enum class Permission(val key: String, val displayName: String) {
    PROJECTS("projects", "Проекты"),
    TNPA("tnpa", "ТНПА"),
    EMPLOYEES("employees", "Сотрудники"),
    PAYROLL("payroll", "Зарплата"),
    EXPENSES_ALL("expenses_all", "Все расходы"),
    EXPENSES_MANAGE_ALL("expenses_manage_all", "Управление расходами сотрудников"),
    DIRECTOR_EXPENSES("director_expenses", "Расходы директоров"),
    BUSINESS_TRIPS_ALL("business_trips_all", "Все командировки"),
    BUSINESS_TRIPS_MANAGE_ALL("business_trips_manage_all", "Управление командировками сотрудников"),
    VACATIONS_ALL("vacations_all", "Все отпуска"),
    VACATIONS_MANAGE_ALL("vacations_manage_all", "Управление отсутствиями сотрудников"),
    DAYOFFS_ALL("dayoffs_all", "Все выходные"),
    NOTIFICATIONS("notifications", "Уведомления"),
    NOTIFICATIONS_ALL_VIEW("notifications_all_view", "Просмотр общих уведомлений"),
    ANALYTICS("analytics", "Аналитика"),
    COST_CALCULATION("cost_calculation", "Себестоимость"),
    TICKETS("tickets", "Билеты"),
    TICKETS_ALL_VIEW("tickets_all_view", "Просмотр всех билетов и чеков"),
    TICKETS_MANAGE_ALL("tickets_manage_all", "Управление чужими билетами"),
    BUSINESS_TRIPS_RETROACTIVE("business_trips_retroactive", "Создание прошедших командировок"),
    PERMISSIONS("permissions", "Права доступа"),
    TIMESHEET("timesheet", "Табель рабочего времени"),
    TIMESHEET_ALL("timesheet_all", "Просмотр и управление табелями сотрудников"),
    CHAT("chat", "PRO-Chat"),
    INCOMES("incomes", "Доходы"),
    PERSONAL_TIMESHEET("personal_timesheet", "Личный табель")
}

enum class ReceiptCategory(val code: String) {
    WITH_RECEIPT("WITH_RECEIPT"),
    WITHOUT_RECEIPT("WITHOUT_RECEIPT");

    companion object {
        fun normalize(value: String?): ReceiptCategory = when (
            value.orEmpty().trim().uppercase()
        ) {
            "WITHOUT_RECEIPT", "PERSONAL" -> WITHOUT_RECEIPT
            else -> WITH_RECEIPT
        }
    }
}

enum class ExpenseScope {
    GENERAL,
    DIRECTOR
}

enum class BusinessTripStatus {
    ACTIVE,
    COMPLETED,
    CANCELLED
}

enum class BalanceTransactionType {
    WITHHOLDING,
    REPAYMENT,
    ADJUSTMENT_INCREASE,
    ADJUSTMENT_DECREASE,
    REVERSAL
}

enum class ConversationType {
    DIRECT
}