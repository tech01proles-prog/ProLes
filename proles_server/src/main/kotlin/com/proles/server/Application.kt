package com.proles.server

import com.proles.server.config.DatabaseFactory
import com.proles.server.config.PermissionMiddleware
import com.proles.server.config.SessionManager
import com.proles.server.config.EmailService
import com.proles.server.routes.authRoutes
import com.proles.server.routes.dataRoutes
import com.proles.server.routes.chatRoutes
import com.proles.server.routes.platformRoutes
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.routing.*
import io.ktor.server.response.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.websocket.*
import kotlin.time.Duration.Companion.seconds
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import com.proles.server.data.*
import at.favre.lib.crypto.bcrypt.BCrypt
import com.proles.server.config.FirebaseService
import io.ktor.server.http.content.staticFiles
import com.proles.server.config.TelegramService
import com.proles.server.model.Permission
import com.proles.server.services.PerDiemService
import java.util.UUID
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.update
import java.io.File
import org.jetbrains.exposed.sql.deleteWhere
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpMethod
import io.ktor.server.plugins.cors.routing.CORS


fun main() {
    embeddedServer(Netty, port = 8080, host = "0.0.0.0", module = Application::module).start(wait = true)
}

fun Application.module() {
    // 🔥 Инициализация Firebase Admin
    FirebaseService.init()

    // 🆕 Инициализация Email сервиса (читает из переменных окружения)
    EmailService.init()

    val databasePassword = System.getenv("DB_PASS")
        ?.takeIf { it.isNotBlank() }
        ?: error("DB_PASS environment variable is required; set it in the server environment")

    DatabaseFactory.init(
        url = System.getenv("DB_URL") ?: "jdbc:postgresql://db:5432/prolescompany_db",
        user = System.getenv("DB_USER") ?: "proles_user",
        password = databasePassword
    )

    transaction {
        exec("ALTER TABLE users ADD COLUMN IF NOT EXISTS is_active BOOLEAN NOT NULL DEFAULT TRUE")
        exec("ALTER TABLE time_entries ALTER COLUMN country TYPE VARCHAR(100), ALTER COLUMN country SET DEFAULT 'BY'")
        exec("ALTER TABLE payroll_calculation_history ADD COLUMN IF NOT EXISTS snapshot_json TEXT NOT NULL DEFAULT ''")
        exec("ALTER TABLE time_entries ADD COLUMN IF NOT EXISTS work_type VARCHAR(20)")
        exec("ALTER TABLE time_entries ADD COLUMN IF NOT EXISTS is_road BOOLEAN NOT NULL DEFAULT FALSE")
        exec("ALTER TABLE salary_components ADD COLUMN IF NOT EXISTS work_type VARCHAR(30)")
        exec("ALTER TABLE salary_records ADD COLUMN IF NOT EXISTS road_amount DOUBLE PRECISION NOT NULL DEFAULT 0")

        // Баланс — append-only журнал. Старые REPAYMENT могли хранить сумму отрицательной;
        // трактуем их по модулю при чтении, не изменяя исторические записи.
        // Представление и триггер должны использовать ту же семантику, что и Kotlin-код.
        exec("""
            CREATE OR REPLACE VIEW employee_balances AS
            SELECT
                u.id AS user_id,
                COALESCE(
                    SUM(
                        CASE ebt.transaction_type
                            WHEN 'WITHHOLDING' THEN ebt.amount
                            WHEN 'ADJUSTMENT_INCREASE' THEN ebt.amount
                            WHEN 'REPAYMENT' THEN -ABS(ebt.amount)
                            WHEN 'ADJUSTMENT_DECREASE' THEN -ABS(ebt.amount)
                            WHEN 'RESET' THEN ebt.amount
                            WHEN 'REVERSAL' THEN
                                CASE original.transaction_type
                                    WHEN 'WITHHOLDING' THEN ebt.amount
                                    WHEN 'ADJUSTMENT_INCREASE' THEN ebt.amount
                                    WHEN 'REPAYMENT' THEN
                                        CASE
                                            WHEN original.amount < 0 AND ebt.amount > 0 THEN ebt.amount
                                            ELSE -ebt.amount
                                        END
                                    WHEN 'ADJUSTMENT_DECREASE' THEN
                                        CASE
                                            WHEN original.amount < 0 AND ebt.amount > 0 THEN ebt.amount
                                            ELSE -ebt.amount
                                        END
                                    ELSE 0
                                END
                            ELSE 0
                        END
                    ),
                    0
                )::NUMERIC(14, 2) AS balance
            FROM users u
            LEFT JOIN employee_balance_transactions ebt
                   ON ebt.user_id = u.id
            LEFT JOIN employee_balance_transactions original
                   ON original.id = ebt.reversed_transaction_id
            GROUP BY u.id
        """.trimIndent())

        exec("""
            CREATE OR REPLACE FUNCTION prevent_negative_employee_balance()
            RETURNS TRIGGER
            LANGUAGE plpgsql
            AS ${'$'}${'$'}DECLARE
                current_balance NUMERIC(14, 2);
                delta NUMERIC(14, 2);
            BEGIN
                PERFORM 1
                  FROM users
                 WHERE id = NEW.user_id
                 FOR UPDATE;

                SELECT balance
                  INTO current_balance
                  FROM employee_balances
                 WHERE user_id = NEW.user_id;

                delta := CASE NEW.transaction_type
                    WHEN 'WITHHOLDING' THEN NEW.amount
                    WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                    WHEN 'REPAYMENT' THEN -ABS(NEW.amount)
                    WHEN 'ADJUSTMENT_DECREASE' THEN -ABS(NEW.amount)
                    WHEN 'REVERSAL' THEN 0
                    ELSE 0
                END;

                IF NEW.transaction_type = 'REVERSAL' THEN
                    SELECT CASE original.transaction_type
                        WHEN 'WITHHOLDING' THEN NEW.amount
                        WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                        WHEN 'REPAYMENT' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        WHEN 'ADJUSTMENT_DECREASE' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        ELSE 0
                    END
                    INTO delta
                    FROM employee_balance_transactions original
                    WHERE original.id = NEW.reversed_transaction_id
                      AND original.user_id = NEW.user_id;

                    IF delta IS NULL THEN
                        RAISE EXCEPTION
                            'Сторнируемая операция не найдена или относится к другому сотруднику'
                            USING ERRCODE = '23514';
                    END IF;
                END IF;

                IF COALESCE(current_balance, 0) + delta < 0 THEN
                    RAISE EXCEPTION
                        'Операция превышает доступный баланс удержаний'
                        USING ERRCODE = '23514';
                END IF;

                RETURN NEW;
            END;${'$'}${'$'}
        """.trimIndent())

        // Для неоплаченных старых расчётов сторнируем предварительные операции.
        // Сумма сторно отрицательная независимо от исходного знака старого REPAYMENT.
        val unpaidSalaryIds = SalaryRecordsTable.selectAll()
            .toList()
            .filter { it[SalaryRecordsTable.status].lowercase() != "paid" }
            .map { it[SalaryRecordsTable.id].value }
            .toSet()
        val balanceRows = EmployeeBalanceTransactionsTable.selectAll().toList()
        val alreadyReversedIds = balanceRows
            .mapNotNull { it[EmployeeBalanceTransactionsTable.reversedTransactionId] }
            .toSet()
        balanceRows
            .filter { row ->
                val salaryRecordId = row[EmployeeBalanceTransactionsTable.salaryRecordId]?.value
                val idempotencyKey = row[EmployeeBalanceTransactionsTable.idempotencyKey].orEmpty()
                val isOldPreviewOperation = salaryRecordId != null &&
                    idempotencyKey.startsWith("salary:$salaryRecordId:") &&
                    (idempotencyKey.endsWith(":withholding") || idempotencyKey.endsWith(":repayment"))
                salaryRecordId != null &&
                    salaryRecordId in unpaidSalaryIds &&
                    isOldPreviewOperation &&
                    row[EmployeeBalanceTransactionsTable.transactionType] in setOf("WITHHOLDING", "REPAYMENT") &&
                    row[EmployeeBalanceTransactionsTable.reversedTransactionId] == null &&
                    row[EmployeeBalanceTransactionsTable.id].value !in alreadyReversedIds
            }
            // Сначала возвращаем прежние погашения (увеличивают баланс), затем снимаем удержания.
            // Это исключает временный отрицательный баланс посреди сторнирования пары операций.
            .sortedBy { row ->
                if (row[EmployeeBalanceTransactionsTable.transactionType] == "REPAYMENT") 0 else 1
            }
            .forEachIndexed { index, original ->
                val originalId = original[EmployeeBalanceTransactionsTable.id].value
                val key = "salary:unpaid-migration:$originalId"
                val alreadyMigrated = EmployeeBalanceTransactionsTable.selectAll()
                    .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                    .limit(1)
                    .any()
                if (!alreadyMigrated) {
                    EmployeeBalanceTransactionsTable.insert {
                        it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                        it[EmployeeBalanceTransactionsTable.userId] =
                            original[EmployeeBalanceTransactionsTable.userId].value
                        it[EmployeeBalanceTransactionsTable.salaryRecordId] =
                            original[EmployeeBalanceTransactionsTable.salaryRecordId]
                        it[EmployeeBalanceTransactionsTable.transactionType] = "REVERSAL"
                        it[EmployeeBalanceTransactionsTable.amount] =
                            original[EmployeeBalanceTransactionsTable.amount].abs().negate()
                        it[EmployeeBalanceTransactionsTable.comment] =
                            "Отмена неподтверждённой операции предварительного расчёта"
                        it[EmployeeBalanceTransactionsTable.createdBy] =
                            original[EmployeeBalanceTransactionsTable.createdBy].value
                        it[EmployeeBalanceTransactionsTable.createdAt] =
                            System.currentTimeMillis() + index
                        it[EmployeeBalanceTransactionsTable.reversedTransactionId] = originalId
                        it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                    }
                }
            }

//        SchemaUtils.createMissingTablesAndColumns(
//            UsersTable, PositionsTable, ProjectsTable, PersonalTimesheetTasksTable,
//            PersonalTimesheetCategoriesTable, TimeEntriesTable, ExpensesTable,
//            IncomesTable,
//            VacationsTable, DayOffsTable, BusinessTripsTable,
//            NotificationsTable, ExpenseReceiptsTable, FcmTokensTable,
//            NotificationPreferencesTable, TelegramLinksTable,
//            RolesTable, RolePermissionsTable, UserPermissionOverridesTable,
//            TicketsTable, TicketRecipientsTable,
//            SalaryComponentsTable,
//            SalaryRecordsTable,
//            SessionsTable,
//            SubprojectsTable,
//            TnpaDocumentsTable,
//            EmployeeBalanceTransactionsTable,
//            ChatConversationsTable,
//            ChatConversationMembersTable,
//            ChatMessagesTable,
//            ChatAttachmentsTable,
//            TicketReceiptsTable
//        )

        exec("CREATE UNIQUE INDEX IF NOT EXISTS chat_member_conversation_user_uidx ON chat_conversation_members(conversation_id, user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_member_user_idx ON chat_conversation_members(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_conversation_created_idx ON chat_messages(conversation_id, created_at DESC)")
        exec("""
            CREATE TABLE IF NOT EXISTS chat_message_deliveries (
                id UUID PRIMARY KEY,
                message_id UUID NOT NULL REFERENCES chat_messages(id) ON DELETE CASCADE,
                user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                delivered_at BIGINT,
                read_at BIGINT,
                UNIQUE(message_id, user_id)
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_user_idx ON chat_message_deliveries(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_message_idx ON chat_message_deliveries(message_id)")

        // 💼 Затраты на реализацию проекта: отдельные записи, чтобы несколько добавлений суммировались.
        exec("""
            CREATE TABLE IF NOT EXISTS project_realization_costs (
                id UUID PRIMARY KEY,
                project_id UUID NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                amount DOUBLE PRECISION NOT NULL DEFAULT 0,
                comment TEXT NOT NULL DEFAULT '',
                date DATE NOT NULL,
                created_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_project_idx ON project_realization_costs(project_id)")
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_date_idx ON project_realization_costs(date)")

        // 🔐 Идемпотентно приводим таблицу настроек уведомлений к актуальной схеме.
        // Это защищает существующие БД, созданные до появления новых настроек.
        exec("""
            CREATE TABLE IF NOT EXISTS notification_preferences (
                id UUID PRIMARY KEY,
                user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
                trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_link_code VARCHAR(20) UNIQUE,
                telegram_linked_at BIGINT,
                telegram_chat_id VARCHAR(100) UNIQUE,
                telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                email VARCHAR(255) NOT NULL DEFAULT ''
            )
        """.trimIndent())
        exec("""
            ALTER TABLE notification_preferences
                ADD COLUMN IF NOT EXISTS trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
             ADD COLUMN IF NOT EXISTS chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_link_code VARCHAR(20),
                ADD COLUMN IF NOT EXISTS telegram_linked_at BIGINT,
                ADD COLUMN IF NOT EXISTS telegram_chat_id VARCHAR(100),
                ADD COLUMN IF NOT EXISTS telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS email VARCHAR(255) NOT NULL DEFAULT ''
        """.trimIndent())
        exec("ALTER TABLE notification_preferences DROP COLUMN IF EXISTS trip_telegram_broadcast, DROP COLUMN IF EXISTS expense_created_enabled")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_user_id ON notification_preferences(user_id)")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_link_code ON notification_preferences(telegram_link_code) WHERE telegram_link_code IS NOT NULL")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_chat_id ON notification_preferences(telegram_chat_id) WHERE telegram_chat_id IS NOT NULL")

        // Множественные чеки, приложенные к одному билету.
        // Существующие записи с одиночным receipt_path остаются совместимыми.
        exec("""
            CREATE TABLE IF NOT EXISTS ticket_receipts (
                id UUID PRIMARY KEY,
                ticket_id UUID NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
                image_url TEXT NOT NULL,
                uploaded_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS ticket_receipts_ticket_idx ON ticket_receipts(ticket_id)")

        // Служебный флаг автоматических расходов (в том числе суточных).
        // expense_scope остаётся GENERAL/DIRECTOR и продолжает управлять видимостью.
        exec("""
            ALTER TABLE expenses
                ADD COLUMN IF NOT EXISTS is_auto_generated BOOLEAN NOT NULL DEFAULT FALSE
        """.trimIndent())

        // Поля, появившиеся после первоначального создания таблицы командировок.
        exec("""
            ALTER TABLE business_trips
                ADD COLUMN IF NOT EXISTS purpose TEXT NOT NULL DEFAULT ''
        """.trimIndent())

        // 🔥 Миграция старых вариантов типа суточных в единый PER_DIEM.
        // Обновляем только значение типа — сами расходы, суммы и связи не затрагиваются.
        exec("UPDATE expenses SET type = 'PER_DIEM' WHERE LOWER(type) IN ('per_diem', 'perdiem')")

        // Помесячная история компонентов зарплаты. NULL-период сохраняет legacy-компоненты
        // с непрерывным действием от effective_from для обратной совместимости.
        exec("""
            ALTER TABLE salary_components
                ADD COLUMN IF NOT EXISTS period_year INTEGER,
                ADD COLUMN IF NOT EXISTS period_month INTEGER,
                ADD COLUMN IF NOT EXISTS source_component_id UUID,
                ADD COLUMN IF NOT EXISTS renew BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS comment_filter TEXT NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS piece_unit VARCHAR(16) NOT NULL DEFAULT 'ENTRY'
        """.trimIndent())
        exec("""
            CREATE UNIQUE INDEX IF NOT EXISTS salary_components_source_period_uidx
            ON salary_components(source_component_id, period_year, period_month)
            WHERE source_component_id IS NOT NULL
              AND period_year IS NOT NULL
              AND period_month IS NOT NULL
        """.trimIndent())

        // Append-only history of every successful salary calculation.
        exec("""
            CREATE TABLE IF NOT EXISTS payroll_calculation_history (
                id UUID PRIMARY KEY,
                salary_record_id UUID NOT NULL,
                employee_id UUID NOT NULL,
                employee_name VARCHAR(150) NOT NULL,
                calculated_by_id UUID,
                calculated_by_name VARCHAR(150) NOT NULL,
                period_year INTEGER NOT NULL,
                period_month INTEGER NOT NULL,
                total_amount DOUBLE PRECISION NOT NULL,
                created_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_created_idx ON payroll_calculation_history(created_at DESC)")
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_record_idx ON payroll_calculation_history(salary_record_id)")

        // Backfill legacy records exactly once, so deleting a history entry stays permanent.
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("""
            WITH backfill_marker AS (
                INSERT INTO application_migrations (key, applied_at)
                VALUES (
                    '2026-12-payroll-calculation-history-backfill',
                    (EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT
                )
                ON CONFLICT (key) DO NOTHING
                RETURNING key
            )
            INSERT INTO payroll_calculation_history (
                id, salary_record_id, employee_id, employee_name,
                calculated_by_id, calculated_by_name,
                period_year, period_month, total_amount, created_at
            )
            SELECT
                gen_random_uuid(), sr.id, sr.user_id, u.name,
                NULL, 'Неизвестно (старый расчёт)',
                sr.period_year, sr.period_month, sr.total_amount, sr.calculated_at
            FROM salary_records sr
            INNER JOIN users u ON u.id = sr.user_id
            CROSS JOIN backfill_marker
        """.trimIndent())

        // 🔥 Инициализируем дефолтные роли
        initDefaultRoles()
        ensureCompanyUser()

    }

    ensurePermissionCompatibilityMigration()
    ensureNotificationBroadcastPermissionMigration()
    ensurePersonalTimesheetDefaultIsUserScoped()
    ensureChatPermissionForExistingRoles()

    // 🆕 Инициализация Telegram Bot после подключения к БД:
    // polling и привязка по коду используют таблицы notification_preferences/telegram_links.
    TelegramService.init(
        token = System.getenv("TELEGRAM_BOT_TOKEN"),
        chatId = System.getenv("TELEGRAM_CHAT_ID")
    )

    // 📒 Запуск сервиса автоматического начисления суточных
    PerDiemService.startScheduler()

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }

    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 45.seconds
        maxFrameSize = 64 * 1024
        masking = false
    }

    install(CORS) {
        allowHost("138.16.177.245", schemes = listOf("http"))

        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        allowHeader("X-Session-Token")

        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
    }


    routing {
        // Legacy receipt URLs remain available only after authentication and
        // ownership/scope checks. Other uploaded files use their dedicated protected APIs.
        get("/uploads/{filePath...}") {
            val session = SessionManager.validate(call.request.headers["X-Session-Token"])
                ?: return@get call.respond(HttpStatusCode.Unauthorized, "Session expired")

            val relativePath = call.parameters.getAll("filePath")?.joinToString("/")
                ?.takeIf { it.isNotBlank() }
                ?: return@get call.respond(HttpStatusCode.NotFound)

            val storageUrl = "/uploads/$relativePath"
            val receiptAndExpense = transaction {
                val receipt = ExpenseReceiptsTable.selectAll()
                    .where { ExpenseReceiptsTable.imageUrl eq storageUrl }
                    .singleOrNull() ?: return@transaction null
                val expense = ExpensesTable.selectAll()
                    .where { ExpensesTable.id eq receipt[ExpenseReceiptsTable.expenseId].value }
                    .singleOrNull() ?: return@transaction null
                receipt to expense
            } ?: return@get call.respond(HttpStatusCode.NotFound)

            val expense = receiptAndExpense.second
            if (expense[ExpensesTable.deletedAt] != null) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            if (
                expense[ExpensesTable.expenseScope] == "DIRECTOR" &&
                !PermissionMiddleware.canView(session.userId, Permission.DIRECTOR_EXPENSES)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }
            if (
                expense[ExpensesTable.userId].value != session.userId &&
                !PermissionMiddleware.canView(session.userId, Permission.EXPENSES_ALL)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }

            val uploadsRoot = File("uploads").canonicalFile
            val file = File(uploadsRoot, relativePath).canonicalFile
            if (!file.toPath().startsWith(uploadsRoot.toPath()) || !file.isFile) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondFile(file)
        }

        get("/health") {
            call.respondText("{ \"status\": \"ok\", \"timestamp\": ${System.currentTimeMillis()} }")
        }
        authRoutes()
        dataRoutes()
        chatRoutes()
        platformRoutes()

        // 🆕 Раздача статики веб-клиента
        staticFiles("/", File("web-client/dist")) {
            default("index.html") // 🔥 Ключевой момент для SPA!
        }
    }
}

// ✅ Функция верхнего уровня (НЕ внутри module!)
private fun initDefaultRoles() {
    transaction {
        // 🎯 ТОЧНАЯ МАТРИЦА ПРАВ: permission -> V/C/E/D
        // V=canView, C=canCreate, E=canEdit, D=canDelete
        data class Actions(val v: Boolean, val c: Boolean, val e: Boolean, val d: Boolean)

        val rolesConfig = mapOf(
            "superadmin" to mapOf(
                "displayName" to "Супер-админ",
                "description" to "Полный доступ ко всему",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, true, true),
                    "payroll" to Actions(true, true, true, true),
                    "expenses_all" to Actions(true, true, true, true),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(true, true, true, true),
                    "vacations_all" to Actions(true, true, true, true),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, true, true),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, true, true, true),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, true, true, true),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "admin" to mapOf(
                "displayName" to "Администратор",
                "description" to "Управление проектами, сотрудниками и финансами",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, true, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, true, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, true, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "director" to mapOf(
                "displayName" to "Директор",
                "description" to "Просмотр аналитики и отчётов",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(true, false, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, false, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, false, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, false, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, false, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, false, false, false),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "tech" to mapOf(
                "displayName" to "Тех. отдел",
                "description" to "Доступ к табелям и техническим разделам",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "logist" to mapOf(
                "displayName" to "Логист",
                "description" to "Управление командировками",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "office" to mapOf(
                "displayName" to "Офис",
                "description" to "Доступ к проектной документации и офисным разделам",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "employee" to mapOf(
                "displayName" to "Сотрудник",
                "description" to "Только свои данные",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            )
        )
        val allPermissionKeys = Permission.entries.map { it.key }.toSet()

        // Создаём или обновляем роли
        rolesConfig.forEach { (roleName, config) ->
            @Suppress("UNCHECKED_CAST")
            val displayName = config["displayName"] as String
            @Suppress("UNCHECKED_CAST")
            val description = config["description"] as String
            @Suppress("UNCHECKED_CAST")
            val permissions = config["permissions"] as Map<String, Actions>
            // Начальные значения для всех permission. Существующие настройки администратора сохраняются.
            val completePermissions = allPermissionKeys.associateWith { permission ->
                permissions[permission] ?: Actions(false, false, false, false)
            }

            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()?.get(RolesTable.id)?.value
                ?: run {
                    val id = UUID.randomUUID()
                    RolesTable.insert {
                        it[RolesTable.id] = id
                        it[RolesTable.name] = roleName
                        it[RolesTable.displayName] = displayName
                        it[RolesTable.description] = description
                    }
                    id
                }

            // 🔄 Обновляем ВСЕ права (не только новые) — миграция
            completePermissions.forEach { (perm, actions) ->
                val existing = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                                (RolePermissionsTable.permission eq perm)
                    }.singleOrNull()

                if (existing == null) {
                    // Existing RBAC settings are administrator-owned. Seed only missing rows.
                    RolePermissionsTable.insert {
                        it[RolePermissionsTable.id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = perm
                        it[canView] = actions.v
                        it[canCreate] = actions.c
                        it[canEdit] = actions.e
                        it[canDelete] = actions.d
                    }
                }
            }
        }

        // Удаляем лишние permissions, которых нет в конфиге
        val validPermissions = allPermissionKeys

        // Находим все уникальные права в БД и удаляем те, которых нет в валидном списке
        val dbPermissions = RolePermissionsTable.selectAll()
            .map { it[RolePermissionsTable.permission] }
            .distinct()
        val permissionsToDelete = dbPermissions.filter { it !in validPermissions }

        // Удаляем устаревшие permissions по одной
        permissionsToDelete.forEach { perm ->
            RolePermissionsTable.deleteWhere {
                RolePermissionsTable.permission eq perm
            }
        }
    }

    // Сбрасываем весь кеш прав после обновления
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
    println("✅ Дефолтные роли инициализированы/обновлены с точной матрицей прав")
}
private fun ensureCompanyUser() {
    transaction {
        val exists = UsersTable.selectAll().where { UsersTable.login eq "proles_company" }.singleOrNull()
        if (exists == null) {
            UsersTable.insert {
                it[id] = UUID.randomUUID()
                it[email] = "proles.company@proles.local"
                it[login] = "proles_company"
                it[lastName] = "Proles"
                it[firstName] = "Company"
                it[name] = "Proles Company"
                it[passwordHash] = BCrypt.withDefaults().hashToString(12, UUID.randomUUID().toString().toCharArray())
                it[role] = "employee"
                it[position] = "Системный пользователь"
            }
            println("✅ Создан системный пользователь расходов: Proles Company")
        } else if (exists[UsersTable.name] != "Proles Company") {
            UsersTable.update({ UsersTable.login eq "proles_company" }) { it[name] = "Proles Company"; it[lastName] = "Proles"; it[firstName] = "Company" }
        }
    }
}

private object ApplicationMigrationsTable : Table("application_migrations") {
    val key = varchar("key", 150)
    val appliedAt = long("applied_at")
    override val primaryKey = PrimaryKey(key)
}

/**
 * One-time compatibility migration for permission keys introduced when access
 * checks were moved from role shortcuts to explicit RBAC permissions.
 */
private fun ensurePermissionCompatibilityMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-rbac-income-and-personal-timesheet"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        // Preserve the old "all incomes" visibility and finance-management actions
        // for custom roles that do not yet have the dedicated INCOMES permission.
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val hasIncomePermission = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!hasIncomePermission) {
                val legacyView = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                if (legacyView != null || legacyManage != null) {
                    RolePermissionsTable.insert {
                        it[id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = Permission.INCOMES.key
                        it[RolePermissionsTable.canView] = legacyView?.get(RolePermissionsTable.canView) ?: false
                        it[RolePermissionsTable.canCreate] = legacyManage?.get(RolePermissionsTable.canCreate) ?: false
                        it[RolePermissionsTable.canEdit] = legacyManage?.get(RolePermissionsTable.canEdit) ?: false
                        it[RolePermissionsTable.canDelete] = legacyManage?.get(RolePermissionsTable.canDelete) ?: false
                    }
                }
            }
        }

        // Preserve access for the existing administrative notification senders.
        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        // Preserve user-level income overrides where the old expense permissions
        // were used to control finance access.
        UsersTable.selectAll().forEach { userRow ->
            val userId = userRow[UsersTable.id].value
            val existingIncomeOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq userId) and
                        (UserPermissionOverridesTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!existingIncomeOverride) {
                val legacyView = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                val canView = legacyView?.get(UserPermissionOverridesTable.canView)
                val canCreate = legacyManage?.get(UserPermissionOverridesTable.canCreate)
                val canEdit = legacyManage?.get(UserPermissionOverridesTable.canEdit)
                val canDelete = legacyManage?.get(UserPermissionOverridesTable.canDelete)
                if (canView != null || canCreate != null || canEdit != null || canDelete != null) {
                    UserPermissionOverridesTable.insert {
                        it[id] = UUID.randomUUID()
                        it[UserPermissionOverridesTable.userId] = userId
                        it[UserPermissionOverridesTable.permission] = Permission.INCOMES.key
                        it[UserPermissionOverridesTable.canView] = canView
                        it[UserPermissionOverridesTable.canCreate] = canCreate
                        it[UserPermissionOverridesTable.canEdit] = canEdit
                        it[UserPermissionOverridesTable.canDelete] = canDelete
                    }
                }
            }
        }

        // Before RBAC existed, the personal timesheet was exposed by a login-only
        // exception. Migrate that exception once to a normal user permission.
        val legacyPersonalTimesheetUserId = UsersTable.selectAll()
            .where { UsersTable.login eq "a.ermashkevich" }
            .singleOrNull()
            ?.get(UsersTable.id)
            ?.value
        if (legacyPersonalTimesheetUserId != null) {
            val existingPersonalOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq legacyPersonalTimesheetUserId) and
                        (UserPermissionOverridesTable.permission eq Permission.PERSONAL_TIMESHEET.key)
                }
                .limit(1)
                .any()
            if (!existingPersonalOverride) {
                UserPermissionOverridesTable.insert {
                    it[id] = UUID.randomUUID()
                    it[UserPermissionOverridesTable.userId] = legacyPersonalTimesheetUserId
                    it[UserPermissionOverridesTable.permission] = Permission.PERSONAL_TIMESHEET.key
                    it[UserPermissionOverridesTable.canView] = true
                    it[UserPermissionOverridesTable.canCreate] = true
                    it[UserPermissionOverridesTable.canEdit] = true
                    it[UserPermissionOverridesTable.canDelete] = true
                }
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
}

/**
 * Existing built-in roles already have a NOTIFICATIONS row with create=false.
 * The generic event/broadcast endpoint is now protected by NOTIFICATIONS.create,
 * so grant that capability to the legacy administrative roles exactly once.
 */
private fun ensureNotificationBroadcastPermissionMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-notification-broadcast-permission"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

/**
 * Personal-timesheet access is user-specific, not a role-wide capability.
 * The legacy account receives a user override in the preceding compatibility migration.
 */
private fun ensurePersonalTimesheetDefaultIsUserScoped() {
    transaction {
        val migrationKey = "2026-12-personal-timesheet-user-scope"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        val superAdminRoleId = RolesTable.selectAll()
            .where { RolesTable.name eq "superadmin" }
            .singleOrNull()
            ?.get(RolesTable.id)
            ?.value
        if (superAdminRoleId != null) {
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq superAdminRoleId) and
                    (RolePermissionsTable.permission eq Permission.PERSONAL_TIMESHEET.key)
            }) {
                it[RolePermissionsTable.canView] = false
                it[RolePermissionsTable.canCreate] = false
                it[RolePermissionsTable.canEdit] = false
                it[RolePermissionsTable.canDelete] = false
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

private fun ensureChatPermissionForExistingRoles() {
    transaction {
        val chatPermission = Permission.CHAT.key
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val exists = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq chatPermission)
                }
                .limit(1)
                .any()
            if (!exists) {
                RolePermissionsTable.insert {
                    it[id] = UUID.randomUUID()
                    it[RolePermissionsTable.roleId] = roleId
                    it[RolePermissionsTable.permission] = chatPermission
                    it[RolePermissionsTable.canView] = true
                    it[RolePermissionsTable.canCreate] = true
                    it[RolePermissionsTable.canEdit] = true
                    it[RolePermissionsTable.canDelete] = true
                }
            }
        }
    }
}
}${'
                current_balance NUMERIC(14, 2);
                delta NUMERIC(14, 2);
            BEGIN
                PERFORM 1
                  FROM users
                 WHERE id = NEW.user_id
                 FOR UPDATE;

                SELECT balance
                  INTO current_balance
                  FROM employee_balances
                 WHERE user_id = NEW.user_id;

                delta := CASE NEW.transaction_type
                    WHEN 'WITHHOLDING' THEN NEW.amount
                    WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                    WHEN 'REPAYMENT' THEN -ABS(NEW.amount)
                    WHEN 'ADJUSTMENT_DECREASE' THEN -ABS(NEW.amount)
                    WHEN 'REVERSAL' THEN 0
                    ELSE 0
                END;

                IF NEW.transaction_type = 'REVERSAL' THEN
                    SELECT CASE original.transaction_type
                        WHEN 'WITHHOLDING' THEN NEW.amount
                        WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                        WHEN 'REPAYMENT' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        WHEN 'ADJUSTMENT_DECREASE' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        ELSE 0
                    END
                    INTO delta
                    FROM employee_balance_transactions original
                    WHERE original.id = NEW.reversed_transaction_id
                      AND original.user_id = NEW.user_id;

                    IF delta IS NULL THEN
                        RAISE EXCEPTION
                            'Сторнируемая операция не найдена или относится к другому сотруднику'
                            USING ERRCODE = '23514';
                    END IF;
                END IF;

                IF COALESCE(current_balance, 0) + delta < 0 THEN
                    RAISE EXCEPTION
                        'Операция превышает доступный баланс удержаний'
                        USING ERRCODE = '23514';
                END IF;

                RETURN NEW;
            END;$$
        """.trimIndent())

        // Для неоплаченных старых расчётов сторнируем предварительные операции.
        // Сумма сторно отрицательная независимо от исходного знака старого REPAYMENT.
        val unpaidSalaryIds = SalaryRecordsTable.selectAll()
            .toList()
            .filter { it[SalaryRecordsTable.status].lowercase() != "paid" }
            .map { it[SalaryRecordsTable.id].value }
            .toSet()
        val balanceRows = EmployeeBalanceTransactionsTable.selectAll().toList()
        val alreadyReversedIds = balanceRows
            .mapNotNull { it[EmployeeBalanceTransactionsTable.reversedTransactionId] }
            .toSet()
        balanceRows
            .filter { row ->
                val salaryRecordId = row[EmployeeBalanceTransactionsTable.salaryRecordId]?.value
                val idempotencyKey = row[EmployeeBalanceTransactionsTable.idempotencyKey].orEmpty()
                val isOldPreviewOperation = salaryRecordId != null &&
                    idempotencyKey.startsWith("salary:$salaryRecordId:") &&
                    (idempotencyKey.endsWith(":withholding") || idempotencyKey.endsWith(":repayment"))
                salaryRecordId != null &&
                    salaryRecordId in unpaidSalaryIds &&
                    isOldPreviewOperation &&
                    row[EmployeeBalanceTransactionsTable.transactionType] in setOf("WITHHOLDING", "REPAYMENT") &&
                    row[EmployeeBalanceTransactionsTable.reversedTransactionId] == null &&
                    row[EmployeeBalanceTransactionsTable.id].value !in alreadyReversedIds
            }
            .forEachIndexed { index, original ->
                val originalId = original[EmployeeBalanceTransactionsTable.id].value
                val key = "salary:unpaid-migration:$originalId"
                val alreadyMigrated = EmployeeBalanceTransactionsTable.selectAll()
                    .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                    .limit(1)
                    .any()
                if (!alreadyMigrated) {
                    EmployeeBalanceTransactionsTable.insert {
                        it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                        it[EmployeeBalanceTransactionsTable.userId] =
                            original[EmployeeBalanceTransactionsTable.userId].value
                        it[EmployeeBalanceTransactionsTable.salaryRecordId] =
                            original[EmployeeBalanceTransactionsTable.salaryRecordId]
                        it[EmployeeBalanceTransactionsTable.transactionType] = "REVERSAL"
                        it[EmployeeBalanceTransactionsTable.amount] =
                            original[EmployeeBalanceTransactionsTable.amount].abs().negate()
                        it[EmployeeBalanceTransactionsTable.comment] =
                            "Отмена неподтверждённой операции предварительного расчёта"
                        it[EmployeeBalanceTransactionsTable.createdBy] =
                            original[EmployeeBalanceTransactionsTable.createdBy].value
                        it[EmployeeBalanceTransactionsTable.createdAt] =
                            System.currentTimeMillis() + index
                        it[EmployeeBalanceTransactionsTable.reversedTransactionId] = originalId
                        it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                    }
                }
            }

//        SchemaUtils.createMissingTablesAndColumns(
//            UsersTable, PositionsTable, ProjectsTable, PersonalTimesheetTasksTable,
//            PersonalTimesheetCategoriesTable, TimeEntriesTable, ExpensesTable,
//            IncomesTable,
//            VacationsTable, DayOffsTable, BusinessTripsTable,
//            NotificationsTable, ExpenseReceiptsTable, FcmTokensTable,
//            NotificationPreferencesTable, TelegramLinksTable,
//            RolesTable, RolePermissionsTable, UserPermissionOverridesTable,
//            TicketsTable, TicketRecipientsTable,
//            SalaryComponentsTable,
//            SalaryRecordsTable,
//            SessionsTable,
//            SubprojectsTable,
//            TnpaDocumentsTable,
//            EmployeeBalanceTransactionsTable,
//            ChatConversationsTable,
//            ChatConversationMembersTable,
//            ChatMessagesTable,
//            ChatAttachmentsTable,
//            TicketReceiptsTable
//        )

        exec("CREATE UNIQUE INDEX IF NOT EXISTS chat_member_conversation_user_uidx ON chat_conversation_members(conversation_id, user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_member_user_idx ON chat_conversation_members(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_conversation_created_idx ON chat_messages(conversation_id, created_at DESC)")
        exec("""
            CREATE TABLE IF NOT EXISTS chat_message_deliveries (
                id UUID PRIMARY KEY,
                message_id UUID NOT NULL REFERENCES chat_messages(id) ON DELETE CASCADE,
                user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                delivered_at BIGINT,
                read_at BIGINT,
                UNIQUE(message_id, user_id)
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_user_idx ON chat_message_deliveries(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_message_idx ON chat_message_deliveries(message_id)")

        // 💼 Затраты на реализацию проекта: отдельные записи, чтобы несколько добавлений суммировались.
        exec("""
            CREATE TABLE IF NOT EXISTS project_realization_costs (
                id UUID PRIMARY KEY,
                project_id UUID NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                amount DOUBLE PRECISION NOT NULL DEFAULT 0,
                comment TEXT NOT NULL DEFAULT '',
                date DATE NOT NULL,
                created_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_project_idx ON project_realization_costs(project_id)")
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_date_idx ON project_realization_costs(date)")

        // 🔐 Идемпотентно приводим таблицу настроек уведомлений к актуальной схеме.
        // Это защищает существующие БД, созданные до появления новых настроек.
        exec("""
            CREATE TABLE IF NOT EXISTS notification_preferences (
                id UUID PRIMARY KEY,
                user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
                trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_link_code VARCHAR(20) UNIQUE,
                telegram_linked_at BIGINT,
                telegram_chat_id VARCHAR(100) UNIQUE,
                telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                email VARCHAR(255) NOT NULL DEFAULT ''
            )
        """.trimIndent())
        exec("""
            ALTER TABLE notification_preferences
                ADD COLUMN IF NOT EXISTS trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
             ADD COLUMN IF NOT EXISTS chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_link_code VARCHAR(20),
                ADD COLUMN IF NOT EXISTS telegram_linked_at BIGINT,
                ADD COLUMN IF NOT EXISTS telegram_chat_id VARCHAR(100),
                ADD COLUMN IF NOT EXISTS telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS email VARCHAR(255) NOT NULL DEFAULT ''
        """.trimIndent())
        exec("ALTER TABLE notification_preferences DROP COLUMN IF EXISTS trip_telegram_broadcast, DROP COLUMN IF EXISTS expense_created_enabled")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_user_id ON notification_preferences(user_id)")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_link_code ON notification_preferences(telegram_link_code) WHERE telegram_link_code IS NOT NULL")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_chat_id ON notification_preferences(telegram_chat_id) WHERE telegram_chat_id IS NOT NULL")

        // Множественные чеки, приложенные к одному билету.
        // Существующие записи с одиночным receipt_path остаются совместимыми.
        exec("""
            CREATE TABLE IF NOT EXISTS ticket_receipts (
                id UUID PRIMARY KEY,
                ticket_id UUID NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
                image_url TEXT NOT NULL,
                uploaded_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS ticket_receipts_ticket_idx ON ticket_receipts(ticket_id)")

        // Служебный флаг автоматических расходов (в том числе суточных).
        // expense_scope остаётся GENERAL/DIRECTOR и продолжает управлять видимостью.
        exec("""
            ALTER TABLE expenses
                ADD COLUMN IF NOT EXISTS is_auto_generated BOOLEAN NOT NULL DEFAULT FALSE
        """.trimIndent())

        // Поля, появившиеся после первоначального создания таблицы командировок.
        exec("""
            ALTER TABLE business_trips
                ADD COLUMN IF NOT EXISTS purpose TEXT NOT NULL DEFAULT ''
        """.trimIndent())

        // 🔥 Миграция старых вариантов типа суточных в единый PER_DIEM.
        // Обновляем только значение типа — сами расходы, суммы и связи не затрагиваются.
        exec("UPDATE expenses SET type = 'PER_DIEM' WHERE LOWER(type) IN ('per_diem', 'perdiem')")

        // Помесячная история компонентов зарплаты. NULL-период сохраняет legacy-компоненты
        // с непрерывным действием от effective_from для обратной совместимости.
        exec("""
            ALTER TABLE salary_components
                ADD COLUMN IF NOT EXISTS period_year INTEGER,
                ADD COLUMN IF NOT EXISTS period_month INTEGER,
                ADD COLUMN IF NOT EXISTS source_component_id UUID,
                ADD COLUMN IF NOT EXISTS renew BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS comment_filter TEXT NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS piece_unit VARCHAR(16) NOT NULL DEFAULT 'ENTRY'
        """.trimIndent())
        exec("""
            CREATE UNIQUE INDEX IF NOT EXISTS salary_components_source_period_uidx
            ON salary_components(source_component_id, period_year, period_month)
            WHERE source_component_id IS NOT NULL
              AND period_year IS NOT NULL
              AND period_month IS NOT NULL
        """.trimIndent())

        // Append-only history of every successful salary calculation.
        exec("""
            CREATE TABLE IF NOT EXISTS payroll_calculation_history (
                id UUID PRIMARY KEY,
                salary_record_id UUID NOT NULL,
                employee_id UUID NOT NULL,
                employee_name VARCHAR(150) NOT NULL,
                calculated_by_id UUID,
                calculated_by_name VARCHAR(150) NOT NULL,
                period_year INTEGER NOT NULL,
                period_month INTEGER NOT NULL,
                total_amount DOUBLE PRECISION NOT NULL,
                created_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_created_idx ON payroll_calculation_history(created_at DESC)")
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_record_idx ON payroll_calculation_history(salary_record_id)")

        // Backfill legacy records exactly once, so deleting a history entry stays permanent.
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("""
            WITH backfill_marker AS (
                INSERT INTO application_migrations (key, applied_at)
                VALUES (
                    '2026-12-payroll-calculation-history-backfill',
                    (EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT
                )
                ON CONFLICT (key) DO NOTHING
                RETURNING key
            )
            INSERT INTO payroll_calculation_history (
                id, salary_record_id, employee_id, employee_name,
                calculated_by_id, calculated_by_name,
                period_year, period_month, total_amount, created_at
            )
            SELECT
                gen_random_uuid(), sr.id, sr.user_id, u.name,
                NULL, 'Неизвестно (старый расчёт)',
                sr.period_year, sr.period_month, sr.total_amount, sr.calculated_at
            FROM salary_records sr
            INNER JOIN users u ON u.id = sr.user_id
            CROSS JOIN backfill_marker
        """.trimIndent())

        // 🔥 Инициализируем дефолтные роли
        initDefaultRoles()
        ensureCompanyUser()

    }

    ensurePermissionCompatibilityMigration()
    ensureNotificationBroadcastPermissionMigration()
    ensurePersonalTimesheetDefaultIsUserScoped()
    ensureChatPermissionForExistingRoles()

    // 🆕 Инициализация Telegram Bot после подключения к БД:
    // polling и привязка по коду используют таблицы notification_preferences/telegram_links.
    TelegramService.init(
        token = System.getenv("TELEGRAM_BOT_TOKEN"),
        chatId = System.getenv("TELEGRAM_CHAT_ID")
    )

    // 📒 Запуск сервиса автоматического начисления суточных
    PerDiemService.startScheduler()

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }

    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 45.seconds
        maxFrameSize = 64 * 1024
        masking = false
    }

    install(CORS) {
        allowHost("138.16.177.245", schemes = listOf("http"))

        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        allowHeader("X-Session-Token")

        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
    }


    routing {
        // Legacy receipt URLs remain available only after authentication and
        // ownership/scope checks. Other uploaded files use their dedicated protected APIs.
        get("/uploads/{filePath...}") {
            val session = SessionManager.validate(call.request.headers["X-Session-Token"])
                ?: return@get call.respond(HttpStatusCode.Unauthorized, "Session expired")

            val relativePath = call.parameters.getAll("filePath")?.joinToString("/")
                ?.takeIf { it.isNotBlank() }
                ?: return@get call.respond(HttpStatusCode.NotFound)

            val storageUrl = "/uploads/$relativePath"
            val receiptAndExpense = transaction {
                val receipt = ExpenseReceiptsTable.selectAll()
                    .where { ExpenseReceiptsTable.imageUrl eq storageUrl }
                    .singleOrNull() ?: return@transaction null
                val expense = ExpensesTable.selectAll()
                    .where { ExpensesTable.id eq receipt[ExpenseReceiptsTable.expenseId].value }
                    .singleOrNull() ?: return@transaction null
                receipt to expense
            } ?: return@get call.respond(HttpStatusCode.NotFound)

            val expense = receiptAndExpense.second
            if (expense[ExpensesTable.deletedAt] != null) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            if (
                expense[ExpensesTable.expenseScope] == "DIRECTOR" &&
                !PermissionMiddleware.canView(session.userId, Permission.DIRECTOR_EXPENSES)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }
            if (
                expense[ExpensesTable.userId].value != session.userId &&
                !PermissionMiddleware.canView(session.userId, Permission.EXPENSES_ALL)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }

            val uploadsRoot = File("uploads").canonicalFile
            val file = File(uploadsRoot, relativePath).canonicalFile
            if (!file.toPath().startsWith(uploadsRoot.toPath()) || !file.isFile) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondFile(file)
        }

        get("/health") {
            call.respondText("{ \"status\": \"ok\", \"timestamp\": ${System.currentTimeMillis()} }")
        }
        authRoutes()
        dataRoutes()
        chatRoutes()
        platformRoutes()

        // 🆕 Раздача статики веб-клиента
        staticFiles("/", File("web-client/dist")) {
            default("index.html") // 🔥 Ключевой момент для SPA!
        }
    }
}

// ✅ Функция верхнего уровня (НЕ внутри module!)
private fun initDefaultRoles() {
    transaction {
        // 🎯 ТОЧНАЯ МАТРИЦА ПРАВ: permission -> V/C/E/D
        // V=canView, C=canCreate, E=canEdit, D=canDelete
        data class Actions(val v: Boolean, val c: Boolean, val e: Boolean, val d: Boolean)

        val rolesConfig = mapOf(
            "superadmin" to mapOf(
                "displayName" to "Супер-админ",
                "description" to "Полный доступ ко всему",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, true, true),
                    "payroll" to Actions(true, true, true, true),
                    "expenses_all" to Actions(true, true, true, true),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(true, true, true, true),
                    "vacations_all" to Actions(true, true, true, true),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, true, true),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, true, true, true),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, true, true, true),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "admin" to mapOf(
                "displayName" to "Администратор",
                "description" to "Управление проектами, сотрудниками и финансами",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, true, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, true, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, true, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "director" to mapOf(
                "displayName" to "Директор",
                "description" to "Просмотр аналитики и отчётов",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(true, false, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, false, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, false, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, false, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, false, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, false, false, false),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "tech" to mapOf(
                "displayName" to "Тех. отдел",
                "description" to "Доступ к табелям и техническим разделам",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "logist" to mapOf(
                "displayName" to "Логист",
                "description" to "Управление командировками",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "office" to mapOf(
                "displayName" to "Офис",
                "description" to "Доступ к проектной документации и офисным разделам",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "employee" to mapOf(
                "displayName" to "Сотрудник",
                "description" to "Только свои данные",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            )
        )
        val allPermissionKeys = Permission.entries.map { it.key }.toSet()

        // Создаём или обновляем роли
        rolesConfig.forEach { (roleName, config) ->
            @Suppress("UNCHECKED_CAST")
            val displayName = config["displayName"] as String
            @Suppress("UNCHECKED_CAST")
            val description = config["description"] as String
            @Suppress("UNCHECKED_CAST")
            val permissions = config["permissions"] as Map<String, Actions>
            // Начальные значения для всех permission. Существующие настройки администратора сохраняются.
            val completePermissions = allPermissionKeys.associateWith { permission ->
                permissions[permission] ?: Actions(false, false, false, false)
            }

            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()?.get(RolesTable.id)?.value
                ?: run {
                    val id = UUID.randomUUID()
                    RolesTable.insert {
                        it[RolesTable.id] = id
                        it[RolesTable.name] = roleName
                        it[RolesTable.displayName] = displayName
                        it[RolesTable.description] = description
                    }
                    id
                }

            // 🔄 Обновляем ВСЕ права (не только новые) — миграция
            completePermissions.forEach { (perm, actions) ->
                val existing = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                                (RolePermissionsTable.permission eq perm)
                    }.singleOrNull()

                if (existing == null) {
                    // Existing RBAC settings are administrator-owned. Seed only missing rows.
                    RolePermissionsTable.insert {
                        it[RolePermissionsTable.id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = perm
                        it[canView] = actions.v
                        it[canCreate] = actions.c
                        it[canEdit] = actions.e
                        it[canDelete] = actions.d
                    }
                }
            }
        }

        // Удаляем лишние permissions, которых нет в конфиге
        val validPermissions = allPermissionKeys

        // Находим все уникальные права в БД и удаляем те, которых нет в валидном списке
        val dbPermissions = RolePermissionsTable.selectAll()
            .map { it[RolePermissionsTable.permission] }
            .distinct()
        val permissionsToDelete = dbPermissions.filter { it !in validPermissions }

        // Удаляем устаревшие permissions по одной
        permissionsToDelete.forEach { perm ->
            RolePermissionsTable.deleteWhere {
                RolePermissionsTable.permission eq perm
            }
        }
    }

    // Сбрасываем весь кеш прав после обновления
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
    println("✅ Дефолтные роли инициализированы/обновлены с точной матрицей прав")
}
private fun ensureCompanyUser() {
    transaction {
        val exists = UsersTable.selectAll().where { UsersTable.login eq "proles_company" }.singleOrNull()
        if (exists == null) {
            UsersTable.insert {
                it[id] = UUID.randomUUID()
                it[email] = "proles.company@proles.local"
                it[login] = "proles_company"
                it[lastName] = "Proles"
                it[firstName] = "Company"
                it[name] = "Proles Company"
                it[passwordHash] = BCrypt.withDefaults().hashToString(12, UUID.randomUUID().toString().toCharArray())
                it[role] = "employee"
                it[position] = "Системный пользователь"
            }
            println("✅ Создан системный пользователь расходов: Proles Company")
        } else if (exists[UsersTable.name] != "Proles Company") {
            UsersTable.update({ UsersTable.login eq "proles_company" }) { it[name] = "Proles Company"; it[lastName] = "Proles"; it[firstName] = "Company" }
        }
    }
}

private object ApplicationMigrationsTable : Table("application_migrations") {
    val key = varchar("key", 150)
    val appliedAt = long("applied_at")
    override val primaryKey = PrimaryKey(key)
}

/**
 * One-time compatibility migration for permission keys introduced when access
 * checks were moved from role shortcuts to explicit RBAC permissions.
 */
private fun ensurePermissionCompatibilityMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-rbac-income-and-personal-timesheet"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        // Preserve the old "all incomes" visibility and finance-management actions
        // for custom roles that do not yet have the dedicated INCOMES permission.
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val hasIncomePermission = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!hasIncomePermission) {
                val legacyView = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                if (legacyView != null || legacyManage != null) {
                    RolePermissionsTable.insert {
                        it[id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = Permission.INCOMES.key
                        it[RolePermissionsTable.canView] = legacyView?.get(RolePermissionsTable.canView) ?: false
                        it[RolePermissionsTable.canCreate] = legacyManage?.get(RolePermissionsTable.canCreate) ?: false
                        it[RolePermissionsTable.canEdit] = legacyManage?.get(RolePermissionsTable.canEdit) ?: false
                        it[RolePermissionsTable.canDelete] = legacyManage?.get(RolePermissionsTable.canDelete) ?: false
                    }
                }
            }
        }

        // Preserve access for the existing administrative notification senders.
        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        // Preserve user-level income overrides where the old expense permissions
        // were used to control finance access.
        UsersTable.selectAll().forEach { userRow ->
            val userId = userRow[UsersTable.id].value
            val existingIncomeOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq userId) and
                        (UserPermissionOverridesTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!existingIncomeOverride) {
                val legacyView = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                val canView = legacyView?.get(UserPermissionOverridesTable.canView)
                val canCreate = legacyManage?.get(UserPermissionOverridesTable.canCreate)
                val canEdit = legacyManage?.get(UserPermissionOverridesTable.canEdit)
                val canDelete = legacyManage?.get(UserPermissionOverridesTable.canDelete)
                if (canView != null || canCreate != null || canEdit != null || canDelete != null) {
                    UserPermissionOverridesTable.insert {
                        it[id] = UUID.randomUUID()
                        it[UserPermissionOverridesTable.userId] = userId
                        it[UserPermissionOverridesTable.permission] = Permission.INCOMES.key
                        it[UserPermissionOverridesTable.canView] = canView
                        it[UserPermissionOverridesTable.canCreate] = canCreate
                        it[UserPermissionOverridesTable.canEdit] = canEdit
                        it[UserPermissionOverridesTable.canDelete] = canDelete
                    }
                }
            }
        }

        // Before RBAC existed, the personal timesheet was exposed by a login-only
        // exception. Migrate that exception once to a normal user permission.
        val legacyPersonalTimesheetUserId = UsersTable.selectAll()
            .where { UsersTable.login eq "a.ermashkevich" }
            .singleOrNull()
            ?.get(UsersTable.id)
            ?.value
        if (legacyPersonalTimesheetUserId != null) {
            val existingPersonalOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq legacyPersonalTimesheetUserId) and
                        (UserPermissionOverridesTable.permission eq Permission.PERSONAL_TIMESHEET.key)
                }
                .limit(1)
                .any()
            if (!existingPersonalOverride) {
                UserPermissionOverridesTable.insert {
                    it[id] = UUID.randomUUID()
                    it[UserPermissionOverridesTable.userId] = legacyPersonalTimesheetUserId
                    it[UserPermissionOverridesTable.permission] = Permission.PERSONAL_TIMESHEET.key
                    it[UserPermissionOverridesTable.canView] = true
                    it[UserPermissionOverridesTable.canCreate] = true
                    it[UserPermissionOverridesTable.canEdit] = true
                    it[UserPermissionOverridesTable.canDelete] = true
                }
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
}

/**
 * Existing built-in roles already have a NOTIFICATIONS row with create=false.
 * The generic event/broadcast endpoint is now protected by NOTIFICATIONS.create,
 * so grant that capability to the legacy administrative roles exactly once.
 */
private fun ensureNotificationBroadcastPermissionMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-notification-broadcast-permission"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

/**
 * Personal-timesheet access is user-specific, not a role-wide capability.
 * The legacy account receives a user override in the preceding compatibility migration.
 */
private fun ensurePersonalTimesheetDefaultIsUserScoped() {
    transaction {
        val migrationKey = "2026-12-personal-timesheet-user-scope"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        val superAdminRoleId = RolesTable.selectAll()
            .where { RolesTable.name eq "superadmin" }
            .singleOrNull()
            ?.get(RolesTable.id)
            ?.value
        if (superAdminRoleId != null) {
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq superAdminRoleId) and
                    (RolePermissionsTable.permission eq Permission.PERSONAL_TIMESHEET.key)
            }) {
                it[RolePermissionsTable.canView] = false
                it[RolePermissionsTable.canCreate] = false
                it[RolePermissionsTable.canEdit] = false
                it[RolePermissionsTable.canDelete] = false
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

private fun ensureChatPermissionForExistingRoles() {
    transaction {
        val chatPermission = Permission.CHAT.key
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val exists = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq chatPermission)
                }
                .limit(1)
                .any()
            if (!exists) {
                RolePermissionsTable.insert {
                    it[id] = UUID.randomUUID()
                    it[RolePermissionsTable.roleId] = roleId
                    it[RolePermissionsTable.permission] = chatPermission
                    it[RolePermissionsTable.canView] = true
                    it[RolePermissionsTable.canCreate] = true
                    it[RolePermissionsTable.canEdit] = true
                    it[RolePermissionsTable.canDelete] = true
                }
            }
        }
    }
}
}DECLARE
                current_balance NUMERIC(14, 2);
                delta NUMERIC(14, 2);
            BEGIN
                PERFORM 1
                  FROM users
                 WHERE id = NEW.user_id
                 FOR UPDATE;

                SELECT balance
                  INTO current_balance
                  FROM employee_balances
                 WHERE user_id = NEW.user_id;

                delta := CASE NEW.transaction_type
                    WHEN 'WITHHOLDING' THEN NEW.amount
                    WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                    WHEN 'REPAYMENT' THEN -ABS(NEW.amount)
                    WHEN 'ADJUSTMENT_DECREASE' THEN -ABS(NEW.amount)
                    WHEN 'REVERSAL' THEN 0
                    ELSE 0
                END;

                IF NEW.transaction_type = 'REVERSAL' THEN
                    SELECT CASE original.transaction_type
                        WHEN 'WITHHOLDING' THEN NEW.amount
                        WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                        WHEN 'REPAYMENT' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        WHEN 'ADJUSTMENT_DECREASE' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        ELSE 0
                    END
                    INTO delta
                    FROM employee_balance_transactions original
                    WHERE original.id = NEW.reversed_transaction_id
                      AND original.user_id = NEW.user_id;

                    IF delta IS NULL THEN
                        RAISE EXCEPTION
                            'Сторнируемая операция не найдена или относится к другому сотруднику'
                            USING ERRCODE = '23514';
                    END IF;
                END IF;

                IF COALESCE(current_balance, 0) + delta < 0 THEN
                    RAISE EXCEPTION
                        'Операция превышает доступный баланс удержаний'
                        USING ERRCODE = '23514';
                END IF;

                RETURN NEW;
            END;$$
        """.trimIndent())

        // Для неоплаченных старых расчётов сторнируем предварительные операции.
        // Сумма сторно отрицательная независимо от исходного знака старого REPAYMENT.
        val unpaidSalaryIds = SalaryRecordsTable.selectAll()
            .toList()
            .filter { it[SalaryRecordsTable.status].lowercase() != "paid" }
            .map { it[SalaryRecordsTable.id].value }
            .toSet()
        val balanceRows = EmployeeBalanceTransactionsTable.selectAll().toList()
        val alreadyReversedIds = balanceRows
            .mapNotNull { it[EmployeeBalanceTransactionsTable.reversedTransactionId] }
            .toSet()
        balanceRows
            .filter { row ->
                val salaryRecordId = row[EmployeeBalanceTransactionsTable.salaryRecordId]?.value
                val idempotencyKey = row[EmployeeBalanceTransactionsTable.idempotencyKey].orEmpty()
                val isOldPreviewOperation = salaryRecordId != null &&
                    idempotencyKey.startsWith("salary:$salaryRecordId:") &&
                    (idempotencyKey.endsWith(":withholding") || idempotencyKey.endsWith(":repayment"))
                salaryRecordId != null &&
                    salaryRecordId in unpaidSalaryIds &&
                    isOldPreviewOperation &&
                    row[EmployeeBalanceTransactionsTable.transactionType] in setOf("WITHHOLDING", "REPAYMENT") &&
                    row[EmployeeBalanceTransactionsTable.reversedTransactionId] == null &&
                    row[EmployeeBalanceTransactionsTable.id].value !in alreadyReversedIds
            }
            .forEachIndexed { index, original ->
                val originalId = original[EmployeeBalanceTransactionsTable.id].value
                val key = "salary:unpaid-migration:$originalId"
                val alreadyMigrated = EmployeeBalanceTransactionsTable.selectAll()
                    .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                    .limit(1)
                    .any()
                if (!alreadyMigrated) {
                    EmployeeBalanceTransactionsTable.insert {
                        it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                        it[EmployeeBalanceTransactionsTable.userId] =
                            original[EmployeeBalanceTransactionsTable.userId].value
                        it[EmployeeBalanceTransactionsTable.salaryRecordId] =
                            original[EmployeeBalanceTransactionsTable.salaryRecordId]
                        it[EmployeeBalanceTransactionsTable.transactionType] = "REVERSAL"
                        it[EmployeeBalanceTransactionsTable.amount] =
                            original[EmployeeBalanceTransactionsTable.amount].abs().negate()
                        it[EmployeeBalanceTransactionsTable.comment] =
                            "Отмена неподтверждённой операции предварительного расчёта"
                        it[EmployeeBalanceTransactionsTable.createdBy] =
                            original[EmployeeBalanceTransactionsTable.createdBy].value
                        it[EmployeeBalanceTransactionsTable.createdAt] =
                            System.currentTimeMillis() + index
                        it[EmployeeBalanceTransactionsTable.reversedTransactionId] = originalId
                        it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                    }
                }
            }

//        SchemaUtils.createMissingTablesAndColumns(
//            UsersTable, PositionsTable, ProjectsTable, PersonalTimesheetTasksTable,
//            PersonalTimesheetCategoriesTable, TimeEntriesTable, ExpensesTable,
//            IncomesTable,
//            VacationsTable, DayOffsTable, BusinessTripsTable,
//            NotificationsTable, ExpenseReceiptsTable, FcmTokensTable,
//            NotificationPreferencesTable, TelegramLinksTable,
//            RolesTable, RolePermissionsTable, UserPermissionOverridesTable,
//            TicketsTable, TicketRecipientsTable,
//            SalaryComponentsTable,
//            SalaryRecordsTable,
//            SessionsTable,
//            SubprojectsTable,
//            TnpaDocumentsTable,
//            EmployeeBalanceTransactionsTable,
//            ChatConversationsTable,
//            ChatConversationMembersTable,
//            ChatMessagesTable,
//            ChatAttachmentsTable,
//            TicketReceiptsTable
//        )

        exec("CREATE UNIQUE INDEX IF NOT EXISTS chat_member_conversation_user_uidx ON chat_conversation_members(conversation_id, user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_member_user_idx ON chat_conversation_members(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_conversation_created_idx ON chat_messages(conversation_id, created_at DESC)")
        exec("""
            CREATE TABLE IF NOT EXISTS chat_message_deliveries (
                id UUID PRIMARY KEY,
                message_id UUID NOT NULL REFERENCES chat_messages(id) ON DELETE CASCADE,
                user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                delivered_at BIGINT,
                read_at BIGINT,
                UNIQUE(message_id, user_id)
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_user_idx ON chat_message_deliveries(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_message_idx ON chat_message_deliveries(message_id)")

        // 💼 Затраты на реализацию проекта: отдельные записи, чтобы несколько добавлений суммировались.
        exec("""
            CREATE TABLE IF NOT EXISTS project_realization_costs (
                id UUID PRIMARY KEY,
                project_id UUID NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                amount DOUBLE PRECISION NOT NULL DEFAULT 0,
                comment TEXT NOT NULL DEFAULT '',
                date DATE NOT NULL,
                created_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_project_idx ON project_realization_costs(project_id)")
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_date_idx ON project_realization_costs(date)")

        // 🔐 Идемпотентно приводим таблицу настроек уведомлений к актуальной схеме.
        // Это защищает существующие БД, созданные до появления новых настроек.
        exec("""
            CREATE TABLE IF NOT EXISTS notification_preferences (
                id UUID PRIMARY KEY,
                user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
                trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_link_code VARCHAR(20) UNIQUE,
                telegram_linked_at BIGINT,
                telegram_chat_id VARCHAR(100) UNIQUE,
                telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                email VARCHAR(255) NOT NULL DEFAULT ''
            )
        """.trimIndent())
        exec("""
            ALTER TABLE notification_preferences
                ADD COLUMN IF NOT EXISTS trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
             ADD COLUMN IF NOT EXISTS chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_link_code VARCHAR(20),
                ADD COLUMN IF NOT EXISTS telegram_linked_at BIGINT,
                ADD COLUMN IF NOT EXISTS telegram_chat_id VARCHAR(100),
                ADD COLUMN IF NOT EXISTS telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS email VARCHAR(255) NOT NULL DEFAULT ''
        """.trimIndent())
        exec("ALTER TABLE notification_preferences DROP COLUMN IF EXISTS trip_telegram_broadcast, DROP COLUMN IF EXISTS expense_created_enabled")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_user_id ON notification_preferences(user_id)")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_link_code ON notification_preferences(telegram_link_code) WHERE telegram_link_code IS NOT NULL")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_chat_id ON notification_preferences(telegram_chat_id) WHERE telegram_chat_id IS NOT NULL")

        // Множественные чеки, приложенные к одному билету.
        // Существующие записи с одиночным receipt_path остаются совместимыми.
        exec("""
            CREATE TABLE IF NOT EXISTS ticket_receipts (
                id UUID PRIMARY KEY,
                ticket_id UUID NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
                image_url TEXT NOT NULL,
                uploaded_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS ticket_receipts_ticket_idx ON ticket_receipts(ticket_id)")

        // Служебный флаг автоматических расходов (в том числе суточных).
        // expense_scope остаётся GENERAL/DIRECTOR и продолжает управлять видимостью.
        exec("""
            ALTER TABLE expenses
                ADD COLUMN IF NOT EXISTS is_auto_generated BOOLEAN NOT NULL DEFAULT FALSE
        """.trimIndent())

        // Поля, появившиеся после первоначального создания таблицы командировок.
        exec("""
            ALTER TABLE business_trips
                ADD COLUMN IF NOT EXISTS purpose TEXT NOT NULL DEFAULT ''
        """.trimIndent())

        // 🔥 Миграция старых вариантов типа суточных в единый PER_DIEM.
        // Обновляем только значение типа — сами расходы, суммы и связи не затрагиваются.
        exec("UPDATE expenses SET type = 'PER_DIEM' WHERE LOWER(type) IN ('per_diem', 'perdiem')")

        // Помесячная история компонентов зарплаты. NULL-период сохраняет legacy-компоненты
        // с непрерывным действием от effective_from для обратной совместимости.
        exec("""
            ALTER TABLE salary_components
                ADD COLUMN IF NOT EXISTS period_year INTEGER,
                ADD COLUMN IF NOT EXISTS period_month INTEGER,
                ADD COLUMN IF NOT EXISTS source_component_id UUID,
                ADD COLUMN IF NOT EXISTS renew BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS comment_filter TEXT NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS piece_unit VARCHAR(16) NOT NULL DEFAULT 'ENTRY'
        """.trimIndent())
        exec("""
            CREATE UNIQUE INDEX IF NOT EXISTS salary_components_source_period_uidx
            ON salary_components(source_component_id, period_year, period_month)
            WHERE source_component_id IS NOT NULL
              AND period_year IS NOT NULL
              AND period_month IS NOT NULL
        """.trimIndent())

        // Append-only history of every successful salary calculation.
        exec("""
            CREATE TABLE IF NOT EXISTS payroll_calculation_history (
                id UUID PRIMARY KEY,
                salary_record_id UUID NOT NULL,
                employee_id UUID NOT NULL,
                employee_name VARCHAR(150) NOT NULL,
                calculated_by_id UUID,
                calculated_by_name VARCHAR(150) NOT NULL,
                period_year INTEGER NOT NULL,
                period_month INTEGER NOT NULL,
                total_amount DOUBLE PRECISION NOT NULL,
                created_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_created_idx ON payroll_calculation_history(created_at DESC)")
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_record_idx ON payroll_calculation_history(salary_record_id)")

        // Backfill legacy records exactly once, so deleting a history entry stays permanent.
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("""
            WITH backfill_marker AS (
                INSERT INTO application_migrations (key, applied_at)
                VALUES (
                    '2026-12-payroll-calculation-history-backfill',
                    (EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT
                )
                ON CONFLICT (key) DO NOTHING
                RETURNING key
            )
            INSERT INTO payroll_calculation_history (
                id, salary_record_id, employee_id, employee_name,
                calculated_by_id, calculated_by_name,
                period_year, period_month, total_amount, created_at
            )
            SELECT
                gen_random_uuid(), sr.id, sr.user_id, u.name,
                NULL, 'Неизвестно (старый расчёт)',
                sr.period_year, sr.period_month, sr.total_amount, sr.calculated_at
            FROM salary_records sr
            INNER JOIN users u ON u.id = sr.user_id
            CROSS JOIN backfill_marker
        """.trimIndent())

        // 🔥 Инициализируем дефолтные роли
        initDefaultRoles()
        ensureCompanyUser()

    }

    ensurePermissionCompatibilityMigration()
    ensureNotificationBroadcastPermissionMigration()
    ensurePersonalTimesheetDefaultIsUserScoped()
    ensureChatPermissionForExistingRoles()

    // 🆕 Инициализация Telegram Bot после подключения к БД:
    // polling и привязка по коду используют таблицы notification_preferences/telegram_links.
    TelegramService.init(
        token = System.getenv("TELEGRAM_BOT_TOKEN"),
        chatId = System.getenv("TELEGRAM_CHAT_ID")
    )

    // 📒 Запуск сервиса автоматического начисления суточных
    PerDiemService.startScheduler()

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }

    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 45.seconds
        maxFrameSize = 64 * 1024
        masking = false
    }

    install(CORS) {
        allowHost("138.16.177.245", schemes = listOf("http"))

        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        allowHeader("X-Session-Token")

        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
    }


    routing {
        // Legacy receipt URLs remain available only after authentication and
        // ownership/scope checks. Other uploaded files use their dedicated protected APIs.
        get("/uploads/{filePath...}") {
            val session = SessionManager.validate(call.request.headers["X-Session-Token"])
                ?: return@get call.respond(HttpStatusCode.Unauthorized, "Session expired")

            val relativePath = call.parameters.getAll("filePath")?.joinToString("/")
                ?.takeIf { it.isNotBlank() }
                ?: return@get call.respond(HttpStatusCode.NotFound)

            val storageUrl = "/uploads/$relativePath"
            val receiptAndExpense = transaction {
                val receipt = ExpenseReceiptsTable.selectAll()
                    .where { ExpenseReceiptsTable.imageUrl eq storageUrl }
                    .singleOrNull() ?: return@transaction null
                val expense = ExpensesTable.selectAll()
                    .where { ExpensesTable.id eq receipt[ExpenseReceiptsTable.expenseId].value }
                    .singleOrNull() ?: return@transaction null
                receipt to expense
            } ?: return@get call.respond(HttpStatusCode.NotFound)

            val expense = receiptAndExpense.second
            if (expense[ExpensesTable.deletedAt] != null) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            if (
                expense[ExpensesTable.expenseScope] == "DIRECTOR" &&
                !PermissionMiddleware.canView(session.userId, Permission.DIRECTOR_EXPENSES)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }
            if (
                expense[ExpensesTable.userId].value != session.userId &&
                !PermissionMiddleware.canView(session.userId, Permission.EXPENSES_ALL)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }

            val uploadsRoot = File("uploads").canonicalFile
            val file = File(uploadsRoot, relativePath).canonicalFile
            if (!file.toPath().startsWith(uploadsRoot.toPath()) || !file.isFile) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondFile(file)
        }

        get("/health") {
            call.respondText("{ \"status\": \"ok\", \"timestamp\": ${System.currentTimeMillis()} }")
        }
        authRoutes()
        dataRoutes()
        chatRoutes()
        platformRoutes()

        // 🆕 Раздача статики веб-клиента
        staticFiles("/", File("web-client/dist")) {
            default("index.html") // 🔥 Ключевой момент для SPA!
        }
    }
}

// ✅ Функция верхнего уровня (НЕ внутри module!)
private fun initDefaultRoles() {
    transaction {
        // 🎯 ТОЧНАЯ МАТРИЦА ПРАВ: permission -> V/C/E/D
        // V=canView, C=canCreate, E=canEdit, D=canDelete
        data class Actions(val v: Boolean, val c: Boolean, val e: Boolean, val d: Boolean)

        val rolesConfig = mapOf(
            "superadmin" to mapOf(
                "displayName" to "Супер-админ",
                "description" to "Полный доступ ко всему",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, true, true),
                    "payroll" to Actions(true, true, true, true),
                    "expenses_all" to Actions(true, true, true, true),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(true, true, true, true),
                    "vacations_all" to Actions(true, true, true, true),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, true, true),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, true, true, true),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, true, true, true),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "admin" to mapOf(
                "displayName" to "Администратор",
                "description" to "Управление проектами, сотрудниками и финансами",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, true, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, true, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, true, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "director" to mapOf(
                "displayName" to "Директор",
                "description" to "Просмотр аналитики и отчётов",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(true, false, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, false, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, false, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, false, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, false, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, false, false, false),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "tech" to mapOf(
                "displayName" to "Тех. отдел",
                "description" to "Доступ к табелям и техническим разделам",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "logist" to mapOf(
                "displayName" to "Логист",
                "description" to "Управление командировками",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "office" to mapOf(
                "displayName" to "Офис",
                "description" to "Доступ к проектной документации и офисным разделам",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "employee" to mapOf(
                "displayName" to "Сотрудник",
                "description" to "Только свои данные",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            )
        )
        val allPermissionKeys = Permission.entries.map { it.key }.toSet()

        // Создаём или обновляем роли
        rolesConfig.forEach { (roleName, config) ->
            @Suppress("UNCHECKED_CAST")
            val displayName = config["displayName"] as String
            @Suppress("UNCHECKED_CAST")
            val description = config["description"] as String
            @Suppress("UNCHECKED_CAST")
            val permissions = config["permissions"] as Map<String, Actions>
            // Начальные значения для всех permission. Существующие настройки администратора сохраняются.
            val completePermissions = allPermissionKeys.associateWith { permission ->
                permissions[permission] ?: Actions(false, false, false, false)
            }

            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()?.get(RolesTable.id)?.value
                ?: run {
                    val id = UUID.randomUUID()
                    RolesTable.insert {
                        it[RolesTable.id] = id
                        it[RolesTable.name] = roleName
                        it[RolesTable.displayName] = displayName
                        it[RolesTable.description] = description
                    }
                    id
                }

            // 🔄 Обновляем ВСЕ права (не только новые) — миграция
            completePermissions.forEach { (perm, actions) ->
                val existing = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                                (RolePermissionsTable.permission eq perm)
                    }.singleOrNull()

                if (existing == null) {
                    // Existing RBAC settings are administrator-owned. Seed only missing rows.
                    RolePermissionsTable.insert {
                        it[RolePermissionsTable.id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = perm
                        it[canView] = actions.v
                        it[canCreate] = actions.c
                        it[canEdit] = actions.e
                        it[canDelete] = actions.d
                    }
                }
            }
        }

        // Удаляем лишние permissions, которых нет в конфиге
        val validPermissions = allPermissionKeys

        // Находим все уникальные права в БД и удаляем те, которых нет в валидном списке
        val dbPermissions = RolePermissionsTable.selectAll()
            .map { it[RolePermissionsTable.permission] }
            .distinct()
        val permissionsToDelete = dbPermissions.filter { it !in validPermissions }

        // Удаляем устаревшие permissions по одной
        permissionsToDelete.forEach { perm ->
            RolePermissionsTable.deleteWhere {
                RolePermissionsTable.permission eq perm
            }
        }
    }

    // Сбрасываем весь кеш прав после обновления
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
    println("✅ Дефолтные роли инициализированы/обновлены с точной матрицей прав")
}
private fun ensureCompanyUser() {
    transaction {
        val exists = UsersTable.selectAll().where { UsersTable.login eq "proles_company" }.singleOrNull()
        if (exists == null) {
            UsersTable.insert {
                it[id] = UUID.randomUUID()
                it[email] = "proles.company@proles.local"
                it[login] = "proles_company"
                it[lastName] = "Proles"
                it[firstName] = "Company"
                it[name] = "Proles Company"
                it[passwordHash] = BCrypt.withDefaults().hashToString(12, UUID.randomUUID().toString().toCharArray())
                it[role] = "employee"
                it[position] = "Системный пользователь"
            }
            println("✅ Создан системный пользователь расходов: Proles Company")
        } else if (exists[UsersTable.name] != "Proles Company") {
            UsersTable.update({ UsersTable.login eq "proles_company" }) { it[name] = "Proles Company"; it[lastName] = "Proles"; it[firstName] = "Company" }
        }
    }
}

private object ApplicationMigrationsTable : Table("application_migrations") {
    val key = varchar("key", 150)
    val appliedAt = long("applied_at")
    override val primaryKey = PrimaryKey(key)
}

/**
 * One-time compatibility migration for permission keys introduced when access
 * checks were moved from role shortcuts to explicit RBAC permissions.
 */
private fun ensurePermissionCompatibilityMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-rbac-income-and-personal-timesheet"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        // Preserve the old "all incomes" visibility and finance-management actions
        // for custom roles that do not yet have the dedicated INCOMES permission.
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val hasIncomePermission = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!hasIncomePermission) {
                val legacyView = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                if (legacyView != null || legacyManage != null) {
                    RolePermissionsTable.insert {
                        it[id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = Permission.INCOMES.key
                        it[RolePermissionsTable.canView] = legacyView?.get(RolePermissionsTable.canView) ?: false
                        it[RolePermissionsTable.canCreate] = legacyManage?.get(RolePermissionsTable.canCreate) ?: false
                        it[RolePermissionsTable.canEdit] = legacyManage?.get(RolePermissionsTable.canEdit) ?: false
                        it[RolePermissionsTable.canDelete] = legacyManage?.get(RolePermissionsTable.canDelete) ?: false
                    }
                }
            }
        }

        // Preserve access for the existing administrative notification senders.
        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        // Preserve user-level income overrides where the old expense permissions
        // were used to control finance access.
        UsersTable.selectAll().forEach { userRow ->
            val userId = userRow[UsersTable.id].value
            val existingIncomeOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq userId) and
                        (UserPermissionOverridesTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!existingIncomeOverride) {
                val legacyView = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                val canView = legacyView?.get(UserPermissionOverridesTable.canView)
                val canCreate = legacyManage?.get(UserPermissionOverridesTable.canCreate)
                val canEdit = legacyManage?.get(UserPermissionOverridesTable.canEdit)
                val canDelete = legacyManage?.get(UserPermissionOverridesTable.canDelete)
                if (canView != null || canCreate != null || canEdit != null || canDelete != null) {
                    UserPermissionOverridesTable.insert {
                        it[id] = UUID.randomUUID()
                        it[UserPermissionOverridesTable.userId] = userId
                        it[UserPermissionOverridesTable.permission] = Permission.INCOMES.key
                        it[UserPermissionOverridesTable.canView] = canView
                        it[UserPermissionOverridesTable.canCreate] = canCreate
                        it[UserPermissionOverridesTable.canEdit] = canEdit
                        it[UserPermissionOverridesTable.canDelete] = canDelete
                    }
                }
            }
        }

        // Before RBAC existed, the personal timesheet was exposed by a login-only
        // exception. Migrate that exception once to a normal user permission.
        val legacyPersonalTimesheetUserId = UsersTable.selectAll()
            .where { UsersTable.login eq "a.ermashkevich" }
            .singleOrNull()
            ?.get(UsersTable.id)
            ?.value
        if (legacyPersonalTimesheetUserId != null) {
            val existingPersonalOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq legacyPersonalTimesheetUserId) and
                        (UserPermissionOverridesTable.permission eq Permission.PERSONAL_TIMESHEET.key)
                }
                .limit(1)
                .any()
            if (!existingPersonalOverride) {
                UserPermissionOverridesTable.insert {
                    it[id] = UUID.randomUUID()
                    it[UserPermissionOverridesTable.userId] = legacyPersonalTimesheetUserId
                    it[UserPermissionOverridesTable.permission] = Permission.PERSONAL_TIMESHEET.key
                    it[UserPermissionOverridesTable.canView] = true
                    it[UserPermissionOverridesTable.canCreate] = true
                    it[UserPermissionOverridesTable.canEdit] = true
                    it[UserPermissionOverridesTable.canDelete] = true
                }
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
}

/**
 * Existing built-in roles already have a NOTIFICATIONS row with create=false.
 * The generic event/broadcast endpoint is now protected by NOTIFICATIONS.create,
 * so grant that capability to the legacy administrative roles exactly once.
 */
private fun ensureNotificationBroadcastPermissionMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-notification-broadcast-permission"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

/**
 * Personal-timesheet access is user-specific, not a role-wide capability.
 * The legacy account receives a user override in the preceding compatibility migration.
 */
private fun ensurePersonalTimesheetDefaultIsUserScoped() {
    transaction {
        val migrationKey = "2026-12-personal-timesheet-user-scope"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        val superAdminRoleId = RolesTable.selectAll()
            .where { RolesTable.name eq "superadmin" }
            .singleOrNull()
            ?.get(RolesTable.id)
            ?.value
        if (superAdminRoleId != null) {
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq superAdminRoleId) and
                    (RolePermissionsTable.permission eq Permission.PERSONAL_TIMESHEET.key)
            }) {
                it[RolePermissionsTable.canView] = false
                it[RolePermissionsTable.canCreate] = false
                it[RolePermissionsTable.canEdit] = false
                it[RolePermissionsTable.canDelete] = false
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

private fun ensureChatPermissionForExistingRoles() {
    transaction {
        val chatPermission = Permission.CHAT.key
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val exists = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq chatPermission)
                }
                .limit(1)
                .any()
            if (!exists) {
                RolePermissionsTable.insert {
                    it[id] = UUID.randomUUID()
                    it[RolePermissionsTable.roleId] = roleId
                    it[RolePermissionsTable.permission] = chatPermission
                    it[RolePermissionsTable.canView] = true
                    it[RolePermissionsTable.canCreate] = true
                    it[RolePermissionsTable.canEdit] = true
                    it[RolePermissionsTable.canDelete] = true
                }
            }
        }
    }
}
}${'

        // Для неоплаченных старых расчётов сторнируем предварительные операции.
        // Сумма сторно отрицательная независимо от исходного знака старого REPAYMENT.
        val unpaidSalaryIds = SalaryRecordsTable.selectAll()
            .toList()
            .filter { it[SalaryRecordsTable.status].lowercase() != "paid" }
            .map { it[SalaryRecordsTable.id].value }
            .toSet()
        val balanceRows = EmployeeBalanceTransactionsTable.selectAll().toList()
        val alreadyReversedIds = balanceRows
            .mapNotNull { it[EmployeeBalanceTransactionsTable.reversedTransactionId] }
            .toSet()
        balanceRows
            .filter { row ->
                val salaryRecordId = row[EmployeeBalanceTransactionsTable.salaryRecordId]?.value
                val idempotencyKey = row[EmployeeBalanceTransactionsTable.idempotencyKey].orEmpty()
                val isOldPreviewOperation = salaryRecordId != null &&
                    idempotencyKey.startsWith("salary:$salaryRecordId:") &&
                    (idempotencyKey.endsWith(":withholding") || idempotencyKey.endsWith(":repayment"))
                salaryRecordId != null &&
                    salaryRecordId in unpaidSalaryIds &&
                    isOldPreviewOperation &&
                    row[EmployeeBalanceTransactionsTable.transactionType] in setOf("WITHHOLDING", "REPAYMENT") &&
                    row[EmployeeBalanceTransactionsTable.reversedTransactionId] == null &&
                    row[EmployeeBalanceTransactionsTable.id].value !in alreadyReversedIds
            }
            .forEachIndexed { index, original ->
                val originalId = original[EmployeeBalanceTransactionsTable.id].value
                val key = "salary:unpaid-migration:$originalId"
                val alreadyMigrated = EmployeeBalanceTransactionsTable.selectAll()
                    .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                    .limit(1)
                    .any()
                if (!alreadyMigrated) {
                    EmployeeBalanceTransactionsTable.insert {
                        it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                        it[EmployeeBalanceTransactionsTable.userId] =
                            original[EmployeeBalanceTransactionsTable.userId].value
                        it[EmployeeBalanceTransactionsTable.salaryRecordId] =
                            original[EmployeeBalanceTransactionsTable.salaryRecordId]
                        it[EmployeeBalanceTransactionsTable.transactionType] = "REVERSAL"
                        it[EmployeeBalanceTransactionsTable.amount] =
                            original[EmployeeBalanceTransactionsTable.amount].abs().negate()
                        it[EmployeeBalanceTransactionsTable.comment] =
                            "Отмена неподтверждённой операции предварительного расчёта"
                        it[EmployeeBalanceTransactionsTable.createdBy] =
                            original[EmployeeBalanceTransactionsTable.createdBy].value
                        it[EmployeeBalanceTransactionsTable.createdAt] =
                            System.currentTimeMillis() + index
                        it[EmployeeBalanceTransactionsTable.reversedTransactionId] = originalId
                        it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                    }
                }
            }

//        SchemaUtils.createMissingTablesAndColumns(
//            UsersTable, PositionsTable, ProjectsTable, PersonalTimesheetTasksTable,
//            PersonalTimesheetCategoriesTable, TimeEntriesTable, ExpensesTable,
//            IncomesTable,
//            VacationsTable, DayOffsTable, BusinessTripsTable,
//            NotificationsTable, ExpenseReceiptsTable, FcmTokensTable,
//            NotificationPreferencesTable, TelegramLinksTable,
//            RolesTable, RolePermissionsTable, UserPermissionOverridesTable,
//            TicketsTable, TicketRecipientsTable,
//            SalaryComponentsTable,
//            SalaryRecordsTable,
//            SessionsTable,
//            SubprojectsTable,
//            TnpaDocumentsTable,
//            EmployeeBalanceTransactionsTable,
//            ChatConversationsTable,
//            ChatConversationMembersTable,
//            ChatMessagesTable,
//            ChatAttachmentsTable,
//            TicketReceiptsTable
//        )

        exec("CREATE UNIQUE INDEX IF NOT EXISTS chat_member_conversation_user_uidx ON chat_conversation_members(conversation_id, user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_member_user_idx ON chat_conversation_members(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_conversation_created_idx ON chat_messages(conversation_id, created_at DESC)")
        exec("""
            CREATE TABLE IF NOT EXISTS chat_message_deliveries (
                id UUID PRIMARY KEY,
                message_id UUID NOT NULL REFERENCES chat_messages(id) ON DELETE CASCADE,
                user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                delivered_at BIGINT,
                read_at BIGINT,
                UNIQUE(message_id, user_id)
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_user_idx ON chat_message_deliveries(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_message_idx ON chat_message_deliveries(message_id)")

        // 💼 Затраты на реализацию проекта: отдельные записи, чтобы несколько добавлений суммировались.
        exec("""
            CREATE TABLE IF NOT EXISTS project_realization_costs (
                id UUID PRIMARY KEY,
                project_id UUID NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                amount DOUBLE PRECISION NOT NULL DEFAULT 0,
                comment TEXT NOT NULL DEFAULT '',
                date DATE NOT NULL,
                created_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_project_idx ON project_realization_costs(project_id)")
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_date_idx ON project_realization_costs(date)")

        // 🔐 Идемпотентно приводим таблицу настроек уведомлений к актуальной схеме.
        // Это защищает существующие БД, созданные до появления новых настроек.
        exec("""
            CREATE TABLE IF NOT EXISTS notification_preferences (
                id UUID PRIMARY KEY,
                user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
                trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_link_code VARCHAR(20) UNIQUE,
                telegram_linked_at BIGINT,
                telegram_chat_id VARCHAR(100) UNIQUE,
                telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                email VARCHAR(255) NOT NULL DEFAULT ''
            )
        """.trimIndent())
        exec("""
            ALTER TABLE notification_preferences
                ADD COLUMN IF NOT EXISTS trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
             ADD COLUMN IF NOT EXISTS chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_link_code VARCHAR(20),
                ADD COLUMN IF NOT EXISTS telegram_linked_at BIGINT,
                ADD COLUMN IF NOT EXISTS telegram_chat_id VARCHAR(100),
                ADD COLUMN IF NOT EXISTS telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS email VARCHAR(255) NOT NULL DEFAULT ''
        """.trimIndent())
        exec("ALTER TABLE notification_preferences DROP COLUMN IF EXISTS trip_telegram_broadcast, DROP COLUMN IF EXISTS expense_created_enabled")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_user_id ON notification_preferences(user_id)")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_link_code ON notification_preferences(telegram_link_code) WHERE telegram_link_code IS NOT NULL")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_chat_id ON notification_preferences(telegram_chat_id) WHERE telegram_chat_id IS NOT NULL")

        // Множественные чеки, приложенные к одному билету.
        // Существующие записи с одиночным receipt_path остаются совместимыми.
        exec("""
            CREATE TABLE IF NOT EXISTS ticket_receipts (
                id UUID PRIMARY KEY,
                ticket_id UUID NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
                image_url TEXT NOT NULL,
                uploaded_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS ticket_receipts_ticket_idx ON ticket_receipts(ticket_id)")

        // Служебный флаг автоматических расходов (в том числе суточных).
        // expense_scope остаётся GENERAL/DIRECTOR и продолжает управлять видимостью.
        exec("""
            ALTER TABLE expenses
                ADD COLUMN IF NOT EXISTS is_auto_generated BOOLEAN NOT NULL DEFAULT FALSE
        """.trimIndent())

        // Поля, появившиеся после первоначального создания таблицы командировок.
        exec("""
            ALTER TABLE business_trips
                ADD COLUMN IF NOT EXISTS purpose TEXT NOT NULL DEFAULT ''
        """.trimIndent())

        // 🔥 Миграция старых вариантов типа суточных в единый PER_DIEM.
        // Обновляем только значение типа — сами расходы, суммы и связи не затрагиваются.
        exec("UPDATE expenses SET type = 'PER_DIEM' WHERE LOWER(type) IN ('per_diem', 'perdiem')")

        // Помесячная история компонентов зарплаты. NULL-период сохраняет legacy-компоненты
        // с непрерывным действием от effective_from для обратной совместимости.
        exec("""
            ALTER TABLE salary_components
                ADD COLUMN IF NOT EXISTS period_year INTEGER,
                ADD COLUMN IF NOT EXISTS period_month INTEGER,
                ADD COLUMN IF NOT EXISTS source_component_id UUID,
                ADD COLUMN IF NOT EXISTS renew BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS comment_filter TEXT NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS piece_unit VARCHAR(16) NOT NULL DEFAULT 'ENTRY'
        """.trimIndent())
        exec("""
            CREATE UNIQUE INDEX IF NOT EXISTS salary_components_source_period_uidx
            ON salary_components(source_component_id, period_year, period_month)
            WHERE source_component_id IS NOT NULL
              AND period_year IS NOT NULL
              AND period_month IS NOT NULL
        """.trimIndent())

        // Append-only history of every successful salary calculation.
        exec("""
            CREATE TABLE IF NOT EXISTS payroll_calculation_history (
                id UUID PRIMARY KEY,
                salary_record_id UUID NOT NULL,
                employee_id UUID NOT NULL,
                employee_name VARCHAR(150) NOT NULL,
                calculated_by_id UUID,
                calculated_by_name VARCHAR(150) NOT NULL,
                period_year INTEGER NOT NULL,
                period_month INTEGER NOT NULL,
                total_amount DOUBLE PRECISION NOT NULL,
                created_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_created_idx ON payroll_calculation_history(created_at DESC)")
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_record_idx ON payroll_calculation_history(salary_record_id)")

        // Backfill legacy records exactly once, so deleting a history entry stays permanent.
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("""
            WITH backfill_marker AS (
                INSERT INTO application_migrations (key, applied_at)
                VALUES (
                    '2026-12-payroll-calculation-history-backfill',
                    (EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT
                )
                ON CONFLICT (key) DO NOTHING
                RETURNING key
            )
            INSERT INTO payroll_calculation_history (
                id, salary_record_id, employee_id, employee_name,
                calculated_by_id, calculated_by_name,
                period_year, period_month, total_amount, created_at
            )
            SELECT
                gen_random_uuid(), sr.id, sr.user_id, u.name,
                NULL, 'Неизвестно (старый расчёт)',
                sr.period_year, sr.period_month, sr.total_amount, sr.calculated_at
            FROM salary_records sr
            INNER JOIN users u ON u.id = sr.user_id
            CROSS JOIN backfill_marker
        """.trimIndent())

        // 🔥 Инициализируем дефолтные роли
        initDefaultRoles()
        ensureCompanyUser()

    }

    ensurePermissionCompatibilityMigration()
    ensureNotificationBroadcastPermissionMigration()
    ensurePersonalTimesheetDefaultIsUserScoped()
    ensureChatPermissionForExistingRoles()

    // 🆕 Инициализация Telegram Bot после подключения к БД:
    // polling и привязка по коду используют таблицы notification_preferences/telegram_links.
    TelegramService.init(
        token = System.getenv("TELEGRAM_BOT_TOKEN"),
        chatId = System.getenv("TELEGRAM_CHAT_ID")
    )

    // 📒 Запуск сервиса автоматического начисления суточных
    PerDiemService.startScheduler()

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }

    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 45.seconds
        maxFrameSize = 64 * 1024
        masking = false
    }

    install(CORS) {
        allowHost("138.16.177.245", schemes = listOf("http"))

        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        allowHeader("X-Session-Token")

        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
    }


    routing {
        // Legacy receipt URLs remain available only after authentication and
        // ownership/scope checks. Other uploaded files use their dedicated protected APIs.
        get("/uploads/{filePath...}") {
            val session = SessionManager.validate(call.request.headers["X-Session-Token"])
                ?: return@get call.respond(HttpStatusCode.Unauthorized, "Session expired")

            val relativePath = call.parameters.getAll("filePath")?.joinToString("/")
                ?.takeIf { it.isNotBlank() }
                ?: return@get call.respond(HttpStatusCode.NotFound)

            val storageUrl = "/uploads/$relativePath"
            val receiptAndExpense = transaction {
                val receipt = ExpenseReceiptsTable.selectAll()
                    .where { ExpenseReceiptsTable.imageUrl eq storageUrl }
                    .singleOrNull() ?: return@transaction null
                val expense = ExpensesTable.selectAll()
                    .where { ExpensesTable.id eq receipt[ExpenseReceiptsTable.expenseId].value }
                    .singleOrNull() ?: return@transaction null
                receipt to expense
            } ?: return@get call.respond(HttpStatusCode.NotFound)

            val expense = receiptAndExpense.second
            if (expense[ExpensesTable.deletedAt] != null) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            if (
                expense[ExpensesTable.expenseScope] == "DIRECTOR" &&
                !PermissionMiddleware.canView(session.userId, Permission.DIRECTOR_EXPENSES)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }
            if (
                expense[ExpensesTable.userId].value != session.userId &&
                !PermissionMiddleware.canView(session.userId, Permission.EXPENSES_ALL)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }

            val uploadsRoot = File("uploads").canonicalFile
            val file = File(uploadsRoot, relativePath).canonicalFile
            if (!file.toPath().startsWith(uploadsRoot.toPath()) || !file.isFile) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondFile(file)
        }

        get("/health") {
            call.respondText("{ \"status\": \"ok\", \"timestamp\": ${System.currentTimeMillis()} }")
        }
        authRoutes()
        dataRoutes()
        chatRoutes()
        platformRoutes()

        // 🆕 Раздача статики веб-клиента
        staticFiles("/", File("web-client/dist")) {
            default("index.html") // 🔥 Ключевой момент для SPA!
        }
    }
}

// ✅ Функция верхнего уровня (НЕ внутри module!)
private fun initDefaultRoles() {
    transaction {
        // 🎯 ТОЧНАЯ МАТРИЦА ПРАВ: permission -> V/C/E/D
        // V=canView, C=canCreate, E=canEdit, D=canDelete
        data class Actions(val v: Boolean, val c: Boolean, val e: Boolean, val d: Boolean)

        val rolesConfig = mapOf(
            "superadmin" to mapOf(
                "displayName" to "Супер-админ",
                "description" to "Полный доступ ко всему",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, true, true),
                    "payroll" to Actions(true, true, true, true),
                    "expenses_all" to Actions(true, true, true, true),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(true, true, true, true),
                    "vacations_all" to Actions(true, true, true, true),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, true, true),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, true, true, true),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, true, true, true),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "admin" to mapOf(
                "displayName" to "Администратор",
                "description" to "Управление проектами, сотрудниками и финансами",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, true, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, true, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, true, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "director" to mapOf(
                "displayName" to "Директор",
                "description" to "Просмотр аналитики и отчётов",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(true, false, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, false, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, false, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, false, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, false, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, false, false, false),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "tech" to mapOf(
                "displayName" to "Тех. отдел",
                "description" to "Доступ к табелям и техническим разделам",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "logist" to mapOf(
                "displayName" to "Логист",
                "description" to "Управление командировками",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "office" to mapOf(
                "displayName" to "Офис",
                "description" to "Доступ к проектной документации и офисным разделам",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "employee" to mapOf(
                "displayName" to "Сотрудник",
                "description" to "Только свои данные",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            )
        )
        val allPermissionKeys = Permission.entries.map { it.key }.toSet()

        // Создаём или обновляем роли
        rolesConfig.forEach { (roleName, config) ->
            @Suppress("UNCHECKED_CAST")
            val displayName = config["displayName"] as String
            @Suppress("UNCHECKED_CAST")
            val description = config["description"] as String
            @Suppress("UNCHECKED_CAST")
            val permissions = config["permissions"] as Map<String, Actions>
            // Начальные значения для всех permission. Существующие настройки администратора сохраняются.
            val completePermissions = allPermissionKeys.associateWith { permission ->
                permissions[permission] ?: Actions(false, false, false, false)
            }

            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()?.get(RolesTable.id)?.value
                ?: run {
                    val id = UUID.randomUUID()
                    RolesTable.insert {
                        it[RolesTable.id] = id
                        it[RolesTable.name] = roleName
                        it[RolesTable.displayName] = displayName
                        it[RolesTable.description] = description
                    }
                    id
                }

            // 🔄 Обновляем ВСЕ права (не только новые) — миграция
            completePermissions.forEach { (perm, actions) ->
                val existing = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                                (RolePermissionsTable.permission eq perm)
                    }.singleOrNull()

                if (existing == null) {
                    // Existing RBAC settings are administrator-owned. Seed only missing rows.
                    RolePermissionsTable.insert {
                        it[RolePermissionsTable.id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = perm
                        it[canView] = actions.v
                        it[canCreate] = actions.c
                        it[canEdit] = actions.e
                        it[canDelete] = actions.d
                    }
                }
            }
        }

        // Удаляем лишние permissions, которых нет в конфиге
        val validPermissions = allPermissionKeys

        // Находим все уникальные права в БД и удаляем те, которых нет в валидном списке
        val dbPermissions = RolePermissionsTable.selectAll()
            .map { it[RolePermissionsTable.permission] }
            .distinct()
        val permissionsToDelete = dbPermissions.filter { it !in validPermissions }

        // Удаляем устаревшие permissions по одной
        permissionsToDelete.forEach { perm ->
            RolePermissionsTable.deleteWhere {
                RolePermissionsTable.permission eq perm
            }
        }
    }

    // Сбрасываем весь кеш прав после обновления
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
    println("✅ Дефолтные роли инициализированы/обновлены с точной матрицей прав")
}
private fun ensureCompanyUser() {
    transaction {
        val exists = UsersTable.selectAll().where { UsersTable.login eq "proles_company" }.singleOrNull()
        if (exists == null) {
            UsersTable.insert {
                it[id] = UUID.randomUUID()
                it[email] = "proles.company@proles.local"
                it[login] = "proles_company"
                it[lastName] = "Proles"
                it[firstName] = "Company"
                it[name] = "Proles Company"
                it[passwordHash] = BCrypt.withDefaults().hashToString(12, UUID.randomUUID().toString().toCharArray())
                it[role] = "employee"
                it[position] = "Системный пользователь"
            }
            println("✅ Создан системный пользователь расходов: Proles Company")
        } else if (exists[UsersTable.name] != "Proles Company") {
            UsersTable.update({ UsersTable.login eq "proles_company" }) { it[name] = "Proles Company"; it[lastName] = "Proles"; it[firstName] = "Company" }
        }
    }
}

private object ApplicationMigrationsTable : Table("application_migrations") {
    val key = varchar("key", 150)
    val appliedAt = long("applied_at")
    override val primaryKey = PrimaryKey(key)
}

/**
 * One-time compatibility migration for permission keys introduced when access
 * checks were moved from role shortcuts to explicit RBAC permissions.
 */
private fun ensurePermissionCompatibilityMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-rbac-income-and-personal-timesheet"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        // Preserve the old "all incomes" visibility and finance-management actions
        // for custom roles that do not yet have the dedicated INCOMES permission.
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val hasIncomePermission = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!hasIncomePermission) {
                val legacyView = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                if (legacyView != null || legacyManage != null) {
                    RolePermissionsTable.insert {
                        it[id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = Permission.INCOMES.key
                        it[RolePermissionsTable.canView] = legacyView?.get(RolePermissionsTable.canView) ?: false
                        it[RolePermissionsTable.canCreate] = legacyManage?.get(RolePermissionsTable.canCreate) ?: false
                        it[RolePermissionsTable.canEdit] = legacyManage?.get(RolePermissionsTable.canEdit) ?: false
                        it[RolePermissionsTable.canDelete] = legacyManage?.get(RolePermissionsTable.canDelete) ?: false
                    }
                }
            }
        }

        // Preserve access for the existing administrative notification senders.
        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        // Preserve user-level income overrides where the old expense permissions
        // were used to control finance access.
        UsersTable.selectAll().forEach { userRow ->
            val userId = userRow[UsersTable.id].value
            val existingIncomeOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq userId) and
                        (UserPermissionOverridesTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!existingIncomeOverride) {
                val legacyView = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                val canView = legacyView?.get(UserPermissionOverridesTable.canView)
                val canCreate = legacyManage?.get(UserPermissionOverridesTable.canCreate)
                val canEdit = legacyManage?.get(UserPermissionOverridesTable.canEdit)
                val canDelete = legacyManage?.get(UserPermissionOverridesTable.canDelete)
                if (canView != null || canCreate != null || canEdit != null || canDelete != null) {
                    UserPermissionOverridesTable.insert {
                        it[id] = UUID.randomUUID()
                        it[UserPermissionOverridesTable.userId] = userId
                        it[UserPermissionOverridesTable.permission] = Permission.INCOMES.key
                        it[UserPermissionOverridesTable.canView] = canView
                        it[UserPermissionOverridesTable.canCreate] = canCreate
                        it[UserPermissionOverridesTable.canEdit] = canEdit
                        it[UserPermissionOverridesTable.canDelete] = canDelete
                    }
                }
            }
        }

        // Before RBAC existed, the personal timesheet was exposed by a login-only
        // exception. Migrate that exception once to a normal user permission.
        val legacyPersonalTimesheetUserId = UsersTable.selectAll()
            .where { UsersTable.login eq "a.ermashkevich" }
            .singleOrNull()
            ?.get(UsersTable.id)
            ?.value
        if (legacyPersonalTimesheetUserId != null) {
            val existingPersonalOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq legacyPersonalTimesheetUserId) and
                        (UserPermissionOverridesTable.permission eq Permission.PERSONAL_TIMESHEET.key)
                }
                .limit(1)
                .any()
            if (!existingPersonalOverride) {
                UserPermissionOverridesTable.insert {
                    it[id] = UUID.randomUUID()
                    it[UserPermissionOverridesTable.userId] = legacyPersonalTimesheetUserId
                    it[UserPermissionOverridesTable.permission] = Permission.PERSONAL_TIMESHEET.key
                    it[UserPermissionOverridesTable.canView] = true
                    it[UserPermissionOverridesTable.canCreate] = true
                    it[UserPermissionOverridesTable.canEdit] = true
                    it[UserPermissionOverridesTable.canDelete] = true
                }
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
}

/**
 * Existing built-in roles already have a NOTIFICATIONS row with create=false.
 * The generic event/broadcast endpoint is now protected by NOTIFICATIONS.create,
 * so grant that capability to the legacy administrative roles exactly once.
 */
private fun ensureNotificationBroadcastPermissionMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-notification-broadcast-permission"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

/**
 * Personal-timesheet access is user-specific, not a role-wide capability.
 * The legacy account receives a user override in the preceding compatibility migration.
 */
private fun ensurePersonalTimesheetDefaultIsUserScoped() {
    transaction {
        val migrationKey = "2026-12-personal-timesheet-user-scope"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        val superAdminRoleId = RolesTable.selectAll()
            .where { RolesTable.name eq "superadmin" }
            .singleOrNull()
            ?.get(RolesTable.id)
            ?.value
        if (superAdminRoleId != null) {
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq superAdminRoleId) and
                    (RolePermissionsTable.permission eq Permission.PERSONAL_TIMESHEET.key)
            }) {
                it[RolePermissionsTable.canView] = false
                it[RolePermissionsTable.canCreate] = false
                it[RolePermissionsTable.canEdit] = false
                it[RolePermissionsTable.canDelete] = false
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

private fun ensureChatPermissionForExistingRoles() {
    transaction {
        val chatPermission = Permission.CHAT.key
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val exists = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq chatPermission)
                }
                .limit(1)
                .any()
            if (!exists) {
                RolePermissionsTable.insert {
                    it[id] = UUID.randomUUID()
                    it[RolePermissionsTable.roleId] = roleId
                    it[RolePermissionsTable.permission] = chatPermission
                    it[RolePermissionsTable.canView] = true
                    it[RolePermissionsTable.canCreate] = true
                    it[RolePermissionsTable.canEdit] = true
                    it[RolePermissionsTable.canDelete] = true
                }
            }
        }
    }
}
}${'
                current_balance NUMERIC(14, 2);
                delta NUMERIC(14, 2);
            BEGIN
                PERFORM 1
                  FROM users
                 WHERE id = NEW.user_id
                 FOR UPDATE;

                SELECT balance
                  INTO current_balance
                  FROM employee_balances
                 WHERE user_id = NEW.user_id;

                delta := CASE NEW.transaction_type
                    WHEN 'WITHHOLDING' THEN NEW.amount
                    WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                    WHEN 'REPAYMENT' THEN -ABS(NEW.amount)
                    WHEN 'ADJUSTMENT_DECREASE' THEN -ABS(NEW.amount)
                    WHEN 'REVERSAL' THEN 0
                    ELSE 0
                END;

                IF NEW.transaction_type = 'REVERSAL' THEN
                    SELECT CASE original.transaction_type
                        WHEN 'WITHHOLDING' THEN NEW.amount
                        WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                        WHEN 'REPAYMENT' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        WHEN 'ADJUSTMENT_DECREASE' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        ELSE 0
                    END
                    INTO delta
                    FROM employee_balance_transactions original
                    WHERE original.id = NEW.reversed_transaction_id
                      AND original.user_id = NEW.user_id;

                    IF delta IS NULL THEN
                        RAISE EXCEPTION
                            'Сторнируемая операция не найдена или относится к другому сотруднику'
                            USING ERRCODE = '23514';
                    END IF;
                END IF;

                IF COALESCE(current_balance, 0) + delta < 0 THEN
                    RAISE EXCEPTION
                        'Операция превышает доступный баланс удержаний'
                        USING ERRCODE = '23514';
                END IF;

                RETURN NEW;
            END;$$
        """.trimIndent())

        // Для неоплаченных старых расчётов сторнируем предварительные операции.
        // Сумма сторно отрицательная независимо от исходного знака старого REPAYMENT.
        val unpaidSalaryIds = SalaryRecordsTable.selectAll()
            .toList()
            .filter { it[SalaryRecordsTable.status].lowercase() != "paid" }
            .map { it[SalaryRecordsTable.id].value }
            .toSet()
        val balanceRows = EmployeeBalanceTransactionsTable.selectAll().toList()
        val alreadyReversedIds = balanceRows
            .mapNotNull { it[EmployeeBalanceTransactionsTable.reversedTransactionId] }
            .toSet()
        balanceRows
            .filter { row ->
                val salaryRecordId = row[EmployeeBalanceTransactionsTable.salaryRecordId]?.value
                val idempotencyKey = row[EmployeeBalanceTransactionsTable.idempotencyKey].orEmpty()
                val isOldPreviewOperation = salaryRecordId != null &&
                    idempotencyKey.startsWith("salary:$salaryRecordId:") &&
                    (idempotencyKey.endsWith(":withholding") || idempotencyKey.endsWith(":repayment"))
                salaryRecordId != null &&
                    salaryRecordId in unpaidSalaryIds &&
                    isOldPreviewOperation &&
                    row[EmployeeBalanceTransactionsTable.transactionType] in setOf("WITHHOLDING", "REPAYMENT") &&
                    row[EmployeeBalanceTransactionsTable.reversedTransactionId] == null &&
                    row[EmployeeBalanceTransactionsTable.id].value !in alreadyReversedIds
            }
            .forEachIndexed { index, original ->
                val originalId = original[EmployeeBalanceTransactionsTable.id].value
                val key = "salary:unpaid-migration:$originalId"
                val alreadyMigrated = EmployeeBalanceTransactionsTable.selectAll()
                    .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                    .limit(1)
                    .any()
                if (!alreadyMigrated) {
                    EmployeeBalanceTransactionsTable.insert {
                        it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                        it[EmployeeBalanceTransactionsTable.userId] =
                            original[EmployeeBalanceTransactionsTable.userId].value
                        it[EmployeeBalanceTransactionsTable.salaryRecordId] =
                            original[EmployeeBalanceTransactionsTable.salaryRecordId]
                        it[EmployeeBalanceTransactionsTable.transactionType] = "REVERSAL"
                        it[EmployeeBalanceTransactionsTable.amount] =
                            original[EmployeeBalanceTransactionsTable.amount].abs().negate()
                        it[EmployeeBalanceTransactionsTable.comment] =
                            "Отмена неподтверждённой операции предварительного расчёта"
                        it[EmployeeBalanceTransactionsTable.createdBy] =
                            original[EmployeeBalanceTransactionsTable.createdBy].value
                        it[EmployeeBalanceTransactionsTable.createdAt] =
                            System.currentTimeMillis() + index
                        it[EmployeeBalanceTransactionsTable.reversedTransactionId] = originalId
                        it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                    }
                }
            }

//        SchemaUtils.createMissingTablesAndColumns(
//            UsersTable, PositionsTable, ProjectsTable, PersonalTimesheetTasksTable,
//            PersonalTimesheetCategoriesTable, TimeEntriesTable, ExpensesTable,
//            IncomesTable,
//            VacationsTable, DayOffsTable, BusinessTripsTable,
//            NotificationsTable, ExpenseReceiptsTable, FcmTokensTable,
//            NotificationPreferencesTable, TelegramLinksTable,
//            RolesTable, RolePermissionsTable, UserPermissionOverridesTable,
//            TicketsTable, TicketRecipientsTable,
//            SalaryComponentsTable,
//            SalaryRecordsTable,
//            SessionsTable,
//            SubprojectsTable,
//            TnpaDocumentsTable,
//            EmployeeBalanceTransactionsTable,
//            ChatConversationsTable,
//            ChatConversationMembersTable,
//            ChatMessagesTable,
//            ChatAttachmentsTable,
//            TicketReceiptsTable
//        )

        exec("CREATE UNIQUE INDEX IF NOT EXISTS chat_member_conversation_user_uidx ON chat_conversation_members(conversation_id, user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_member_user_idx ON chat_conversation_members(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_conversation_created_idx ON chat_messages(conversation_id, created_at DESC)")
        exec("""
            CREATE TABLE IF NOT EXISTS chat_message_deliveries (
                id UUID PRIMARY KEY,
                message_id UUID NOT NULL REFERENCES chat_messages(id) ON DELETE CASCADE,
                user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                delivered_at BIGINT,
                read_at BIGINT,
                UNIQUE(message_id, user_id)
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_user_idx ON chat_message_deliveries(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_message_idx ON chat_message_deliveries(message_id)")

        // 💼 Затраты на реализацию проекта: отдельные записи, чтобы несколько добавлений суммировались.
        exec("""
            CREATE TABLE IF NOT EXISTS project_realization_costs (
                id UUID PRIMARY KEY,
                project_id UUID NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                amount DOUBLE PRECISION NOT NULL DEFAULT 0,
                comment TEXT NOT NULL DEFAULT '',
                date DATE NOT NULL,
                created_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_project_idx ON project_realization_costs(project_id)")
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_date_idx ON project_realization_costs(date)")

        // 🔐 Идемпотентно приводим таблицу настроек уведомлений к актуальной схеме.
        // Это защищает существующие БД, созданные до появления новых настроек.
        exec("""
            CREATE TABLE IF NOT EXISTS notification_preferences (
                id UUID PRIMARY KEY,
                user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
                trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_link_code VARCHAR(20) UNIQUE,
                telegram_linked_at BIGINT,
                telegram_chat_id VARCHAR(100) UNIQUE,
                telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                email VARCHAR(255) NOT NULL DEFAULT ''
            )
        """.trimIndent())
        exec("""
            ALTER TABLE notification_preferences
                ADD COLUMN IF NOT EXISTS trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
             ADD COLUMN IF NOT EXISTS chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_link_code VARCHAR(20),
                ADD COLUMN IF NOT EXISTS telegram_linked_at BIGINT,
                ADD COLUMN IF NOT EXISTS telegram_chat_id VARCHAR(100),
                ADD COLUMN IF NOT EXISTS telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS email VARCHAR(255) NOT NULL DEFAULT ''
        """.trimIndent())
        exec("ALTER TABLE notification_preferences DROP COLUMN IF EXISTS trip_telegram_broadcast, DROP COLUMN IF EXISTS expense_created_enabled")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_user_id ON notification_preferences(user_id)")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_link_code ON notification_preferences(telegram_link_code) WHERE telegram_link_code IS NOT NULL")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_chat_id ON notification_preferences(telegram_chat_id) WHERE telegram_chat_id IS NOT NULL")

        // Множественные чеки, приложенные к одному билету.
        // Существующие записи с одиночным receipt_path остаются совместимыми.
        exec("""
            CREATE TABLE IF NOT EXISTS ticket_receipts (
                id UUID PRIMARY KEY,
                ticket_id UUID NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
                image_url TEXT NOT NULL,
                uploaded_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS ticket_receipts_ticket_idx ON ticket_receipts(ticket_id)")

        // Служебный флаг автоматических расходов (в том числе суточных).
        // expense_scope остаётся GENERAL/DIRECTOR и продолжает управлять видимостью.
        exec("""
            ALTER TABLE expenses
                ADD COLUMN IF NOT EXISTS is_auto_generated BOOLEAN NOT NULL DEFAULT FALSE
        """.trimIndent())

        // Поля, появившиеся после первоначального создания таблицы командировок.
        exec("""
            ALTER TABLE business_trips
                ADD COLUMN IF NOT EXISTS purpose TEXT NOT NULL DEFAULT ''
        """.trimIndent())

        // 🔥 Миграция старых вариантов типа суточных в единый PER_DIEM.
        // Обновляем только значение типа — сами расходы, суммы и связи не затрагиваются.
        exec("UPDATE expenses SET type = 'PER_DIEM' WHERE LOWER(type) IN ('per_diem', 'perdiem')")

        // Помесячная история компонентов зарплаты. NULL-период сохраняет legacy-компоненты
        // с непрерывным действием от effective_from для обратной совместимости.
        exec("""
            ALTER TABLE salary_components
                ADD COLUMN IF NOT EXISTS period_year INTEGER,
                ADD COLUMN IF NOT EXISTS period_month INTEGER,
                ADD COLUMN IF NOT EXISTS source_component_id UUID,
                ADD COLUMN IF NOT EXISTS renew BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS comment_filter TEXT NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS piece_unit VARCHAR(16) NOT NULL DEFAULT 'ENTRY'
        """.trimIndent())
        exec("""
            CREATE UNIQUE INDEX IF NOT EXISTS salary_components_source_period_uidx
            ON salary_components(source_component_id, period_year, period_month)
            WHERE source_component_id IS NOT NULL
              AND period_year IS NOT NULL
              AND period_month IS NOT NULL
        """.trimIndent())

        // Append-only history of every successful salary calculation.
        exec("""
            CREATE TABLE IF NOT EXISTS payroll_calculation_history (
                id UUID PRIMARY KEY,
                salary_record_id UUID NOT NULL,
                employee_id UUID NOT NULL,
                employee_name VARCHAR(150) NOT NULL,
                calculated_by_id UUID,
                calculated_by_name VARCHAR(150) NOT NULL,
                period_year INTEGER NOT NULL,
                period_month INTEGER NOT NULL,
                total_amount DOUBLE PRECISION NOT NULL,
                created_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_created_idx ON payroll_calculation_history(created_at DESC)")
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_record_idx ON payroll_calculation_history(salary_record_id)")

        // Backfill legacy records exactly once, so deleting a history entry stays permanent.
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("""
            WITH backfill_marker AS (
                INSERT INTO application_migrations (key, applied_at)
                VALUES (
                    '2026-12-payroll-calculation-history-backfill',
                    (EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT
                )
                ON CONFLICT (key) DO NOTHING
                RETURNING key
            )
            INSERT INTO payroll_calculation_history (
                id, salary_record_id, employee_id, employee_name,
                calculated_by_id, calculated_by_name,
                period_year, period_month, total_amount, created_at
            )
            SELECT
                gen_random_uuid(), sr.id, sr.user_id, u.name,
                NULL, 'Неизвестно (старый расчёт)',
                sr.period_year, sr.period_month, sr.total_amount, sr.calculated_at
            FROM salary_records sr
            INNER JOIN users u ON u.id = sr.user_id
            CROSS JOIN backfill_marker
        """.trimIndent())

        // 🔥 Инициализируем дефолтные роли
        initDefaultRoles()
        ensureCompanyUser()

    }

    ensurePermissionCompatibilityMigration()
    ensureNotificationBroadcastPermissionMigration()
    ensurePersonalTimesheetDefaultIsUserScoped()
    ensureChatPermissionForExistingRoles()

    // 🆕 Инициализация Telegram Bot после подключения к БД:
    // polling и привязка по коду используют таблицы notification_preferences/telegram_links.
    TelegramService.init(
        token = System.getenv("TELEGRAM_BOT_TOKEN"),
        chatId = System.getenv("TELEGRAM_CHAT_ID")
    )

    // 📒 Запуск сервиса автоматического начисления суточных
    PerDiemService.startScheduler()

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }

    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 45.seconds
        maxFrameSize = 64 * 1024
        masking = false
    }

    install(CORS) {
        allowHost("138.16.177.245", schemes = listOf("http"))

        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        allowHeader("X-Session-Token")

        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
    }


    routing {
        // Legacy receipt URLs remain available only after authentication and
        // ownership/scope checks. Other uploaded files use their dedicated protected APIs.
        get("/uploads/{filePath...}") {
            val session = SessionManager.validate(call.request.headers["X-Session-Token"])
                ?: return@get call.respond(HttpStatusCode.Unauthorized, "Session expired")

            val relativePath = call.parameters.getAll("filePath")?.joinToString("/")
                ?.takeIf { it.isNotBlank() }
                ?: return@get call.respond(HttpStatusCode.NotFound)

            val storageUrl = "/uploads/$relativePath"
            val receiptAndExpense = transaction {
                val receipt = ExpenseReceiptsTable.selectAll()
                    .where { ExpenseReceiptsTable.imageUrl eq storageUrl }
                    .singleOrNull() ?: return@transaction null
                val expense = ExpensesTable.selectAll()
                    .where { ExpensesTable.id eq receipt[ExpenseReceiptsTable.expenseId].value }
                    .singleOrNull() ?: return@transaction null
                receipt to expense
            } ?: return@get call.respond(HttpStatusCode.NotFound)

            val expense = receiptAndExpense.second
            if (expense[ExpensesTable.deletedAt] != null) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            if (
                expense[ExpensesTable.expenseScope] == "DIRECTOR" &&
                !PermissionMiddleware.canView(session.userId, Permission.DIRECTOR_EXPENSES)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }
            if (
                expense[ExpensesTable.userId].value != session.userId &&
                !PermissionMiddleware.canView(session.userId, Permission.EXPENSES_ALL)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }

            val uploadsRoot = File("uploads").canonicalFile
            val file = File(uploadsRoot, relativePath).canonicalFile
            if (!file.toPath().startsWith(uploadsRoot.toPath()) || !file.isFile) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondFile(file)
        }

        get("/health") {
            call.respondText("{ \"status\": \"ok\", \"timestamp\": ${System.currentTimeMillis()} }")
        }
        authRoutes()
        dataRoutes()
        chatRoutes()
        platformRoutes()

        // 🆕 Раздача статики веб-клиента
        staticFiles("/", File("web-client/dist")) {
            default("index.html") // 🔥 Ключевой момент для SPA!
        }
    }
}

// ✅ Функция верхнего уровня (НЕ внутри module!)
private fun initDefaultRoles() {
    transaction {
        // 🎯 ТОЧНАЯ МАТРИЦА ПРАВ: permission -> V/C/E/D
        // V=canView, C=canCreate, E=canEdit, D=canDelete
        data class Actions(val v: Boolean, val c: Boolean, val e: Boolean, val d: Boolean)

        val rolesConfig = mapOf(
            "superadmin" to mapOf(
                "displayName" to "Супер-админ",
                "description" to "Полный доступ ко всему",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, true, true),
                    "payroll" to Actions(true, true, true, true),
                    "expenses_all" to Actions(true, true, true, true),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(true, true, true, true),
                    "vacations_all" to Actions(true, true, true, true),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, true, true),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, true, true, true),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, true, true, true),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "admin" to mapOf(
                "displayName" to "Администратор",
                "description" to "Управление проектами, сотрудниками и финансами",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, true, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, true, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, true, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "director" to mapOf(
                "displayName" to "Директор",
                "description" to "Просмотр аналитики и отчётов",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(true, false, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, false, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, false, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, false, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, false, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, false, false, false),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "tech" to mapOf(
                "displayName" to "Тех. отдел",
                "description" to "Доступ к табелям и техническим разделам",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "logist" to mapOf(
                "displayName" to "Логист",
                "description" to "Управление командировками",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "office" to mapOf(
                "displayName" to "Офис",
                "description" to "Доступ к проектной документации и офисным разделам",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "employee" to mapOf(
                "displayName" to "Сотрудник",
                "description" to "Только свои данные",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            )
        )
        val allPermissionKeys = Permission.entries.map { it.key }.toSet()

        // Создаём или обновляем роли
        rolesConfig.forEach { (roleName, config) ->
            @Suppress("UNCHECKED_CAST")
            val displayName = config["displayName"] as String
            @Suppress("UNCHECKED_CAST")
            val description = config["description"] as String
            @Suppress("UNCHECKED_CAST")
            val permissions = config["permissions"] as Map<String, Actions>
            // Начальные значения для всех permission. Существующие настройки администратора сохраняются.
            val completePermissions = allPermissionKeys.associateWith { permission ->
                permissions[permission] ?: Actions(false, false, false, false)
            }

            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()?.get(RolesTable.id)?.value
                ?: run {
                    val id = UUID.randomUUID()
                    RolesTable.insert {
                        it[RolesTable.id] = id
                        it[RolesTable.name] = roleName
                        it[RolesTable.displayName] = displayName
                        it[RolesTable.description] = description
                    }
                    id
                }

            // 🔄 Обновляем ВСЕ права (не только новые) — миграция
            completePermissions.forEach { (perm, actions) ->
                val existing = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                                (RolePermissionsTable.permission eq perm)
                    }.singleOrNull()

                if (existing == null) {
                    // Existing RBAC settings are administrator-owned. Seed only missing rows.
                    RolePermissionsTable.insert {
                        it[RolePermissionsTable.id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = perm
                        it[canView] = actions.v
                        it[canCreate] = actions.c
                        it[canEdit] = actions.e
                        it[canDelete] = actions.d
                    }
                }
            }
        }

        // Удаляем лишние permissions, которых нет в конфиге
        val validPermissions = allPermissionKeys

        // Находим все уникальные права в БД и удаляем те, которых нет в валидном списке
        val dbPermissions = RolePermissionsTable.selectAll()
            .map { it[RolePermissionsTable.permission] }
            .distinct()
        val permissionsToDelete = dbPermissions.filter { it !in validPermissions }

        // Удаляем устаревшие permissions по одной
        permissionsToDelete.forEach { perm ->
            RolePermissionsTable.deleteWhere {
                RolePermissionsTable.permission eq perm
            }
        }
    }

    // Сбрасываем весь кеш прав после обновления
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
    println("✅ Дефолтные роли инициализированы/обновлены с точной матрицей прав")
}
private fun ensureCompanyUser() {
    transaction {
        val exists = UsersTable.selectAll().where { UsersTable.login eq "proles_company" }.singleOrNull()
        if (exists == null) {
            UsersTable.insert {
                it[id] = UUID.randomUUID()
                it[email] = "proles.company@proles.local"
                it[login] = "proles_company"
                it[lastName] = "Proles"
                it[firstName] = "Company"
                it[name] = "Proles Company"
                it[passwordHash] = BCrypt.withDefaults().hashToString(12, UUID.randomUUID().toString().toCharArray())
                it[role] = "employee"
                it[position] = "Системный пользователь"
            }
            println("✅ Создан системный пользователь расходов: Proles Company")
        } else if (exists[UsersTable.name] != "Proles Company") {
            UsersTable.update({ UsersTable.login eq "proles_company" }) { it[name] = "Proles Company"; it[lastName] = "Proles"; it[firstName] = "Company" }
        }
    }
}

private object ApplicationMigrationsTable : Table("application_migrations") {
    val key = varchar("key", 150)
    val appliedAt = long("applied_at")
    override val primaryKey = PrimaryKey(key)
}

/**
 * One-time compatibility migration for permission keys introduced when access
 * checks were moved from role shortcuts to explicit RBAC permissions.
 */
private fun ensurePermissionCompatibilityMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-rbac-income-and-personal-timesheet"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        // Preserve the old "all incomes" visibility and finance-management actions
        // for custom roles that do not yet have the dedicated INCOMES permission.
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val hasIncomePermission = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!hasIncomePermission) {
                val legacyView = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                if (legacyView != null || legacyManage != null) {
                    RolePermissionsTable.insert {
                        it[id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = Permission.INCOMES.key
                        it[RolePermissionsTable.canView] = legacyView?.get(RolePermissionsTable.canView) ?: false
                        it[RolePermissionsTable.canCreate] = legacyManage?.get(RolePermissionsTable.canCreate) ?: false
                        it[RolePermissionsTable.canEdit] = legacyManage?.get(RolePermissionsTable.canEdit) ?: false
                        it[RolePermissionsTable.canDelete] = legacyManage?.get(RolePermissionsTable.canDelete) ?: false
                    }
                }
            }
        }

        // Preserve access for the existing administrative notification senders.
        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        // Preserve user-level income overrides where the old expense permissions
        // were used to control finance access.
        UsersTable.selectAll().forEach { userRow ->
            val userId = userRow[UsersTable.id].value
            val existingIncomeOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq userId) and
                        (UserPermissionOverridesTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!existingIncomeOverride) {
                val legacyView = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                val canView = legacyView?.get(UserPermissionOverridesTable.canView)
                val canCreate = legacyManage?.get(UserPermissionOverridesTable.canCreate)
                val canEdit = legacyManage?.get(UserPermissionOverridesTable.canEdit)
                val canDelete = legacyManage?.get(UserPermissionOverridesTable.canDelete)
                if (canView != null || canCreate != null || canEdit != null || canDelete != null) {
                    UserPermissionOverridesTable.insert {
                        it[id] = UUID.randomUUID()
                        it[UserPermissionOverridesTable.userId] = userId
                        it[UserPermissionOverridesTable.permission] = Permission.INCOMES.key
                        it[UserPermissionOverridesTable.canView] = canView
                        it[UserPermissionOverridesTable.canCreate] = canCreate
                        it[UserPermissionOverridesTable.canEdit] = canEdit
                        it[UserPermissionOverridesTable.canDelete] = canDelete
                    }
                }
            }
        }

        // Before RBAC existed, the personal timesheet was exposed by a login-only
        // exception. Migrate that exception once to a normal user permission.
        val legacyPersonalTimesheetUserId = UsersTable.selectAll()
            .where { UsersTable.login eq "a.ermashkevich" }
            .singleOrNull()
            ?.get(UsersTable.id)
            ?.value
        if (legacyPersonalTimesheetUserId != null) {
            val existingPersonalOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq legacyPersonalTimesheetUserId) and
                        (UserPermissionOverridesTable.permission eq Permission.PERSONAL_TIMESHEET.key)
                }
                .limit(1)
                .any()
            if (!existingPersonalOverride) {
                UserPermissionOverridesTable.insert {
                    it[id] = UUID.randomUUID()
                    it[UserPermissionOverridesTable.userId] = legacyPersonalTimesheetUserId
                    it[UserPermissionOverridesTable.permission] = Permission.PERSONAL_TIMESHEET.key
                    it[UserPermissionOverridesTable.canView] = true
                    it[UserPermissionOverridesTable.canCreate] = true
                    it[UserPermissionOverridesTable.canEdit] = true
                    it[UserPermissionOverridesTable.canDelete] = true
                }
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
}

/**
 * Existing built-in roles already have a NOTIFICATIONS row with create=false.
 * The generic event/broadcast endpoint is now protected by NOTIFICATIONS.create,
 * so grant that capability to the legacy administrative roles exactly once.
 */
private fun ensureNotificationBroadcastPermissionMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-notification-broadcast-permission"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

/**
 * Personal-timesheet access is user-specific, not a role-wide capability.
 * The legacy account receives a user override in the preceding compatibility migration.
 */
private fun ensurePersonalTimesheetDefaultIsUserScoped() {
    transaction {
        val migrationKey = "2026-12-personal-timesheet-user-scope"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        val superAdminRoleId = RolesTable.selectAll()
            .where { RolesTable.name eq "superadmin" }
            .singleOrNull()
            ?.get(RolesTable.id)
            ?.value
        if (superAdminRoleId != null) {
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq superAdminRoleId) and
                    (RolePermissionsTable.permission eq Permission.PERSONAL_TIMESHEET.key)
            }) {
                it[RolePermissionsTable.canView] = false
                it[RolePermissionsTable.canCreate] = false
                it[RolePermissionsTable.canEdit] = false
                it[RolePermissionsTable.canDelete] = false
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

private fun ensureChatPermissionForExistingRoles() {
    transaction {
        val chatPermission = Permission.CHAT.key
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val exists = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq chatPermission)
                }
                .limit(1)
                .any()
            if (!exists) {
                RolePermissionsTable.insert {
                    it[id] = UUID.randomUUID()
                    it[RolePermissionsTable.roleId] = roleId
                    it[RolePermissionsTable.permission] = chatPermission
                    it[RolePermissionsTable.canView] = true
                    it[RolePermissionsTable.canCreate] = true
                    it[RolePermissionsTable.canEdit] = true
                    it[RolePermissionsTable.canDelete] = true
                }
            }
        }
    }
}
}DECLARE
                current_balance NUMERIC(14, 2);
                delta NUMERIC(14, 2);
            BEGIN
                PERFORM 1
                  FROM users
                 WHERE id = NEW.user_id
                 FOR UPDATE;

                SELECT balance
                  INTO current_balance
                  FROM employee_balances
                 WHERE user_id = NEW.user_id;

                delta := CASE NEW.transaction_type
                    WHEN 'WITHHOLDING' THEN NEW.amount
                    WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                    WHEN 'REPAYMENT' THEN -ABS(NEW.amount)
                    WHEN 'ADJUSTMENT_DECREASE' THEN -ABS(NEW.amount)
                    WHEN 'REVERSAL' THEN 0
                    ELSE 0
                END;

                IF NEW.transaction_type = 'REVERSAL' THEN
                    SELECT CASE original.transaction_type
                        WHEN 'WITHHOLDING' THEN NEW.amount
                        WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                        WHEN 'REPAYMENT' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        WHEN 'ADJUSTMENT_DECREASE' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        ELSE 0
                    END
                    INTO delta
                    FROM employee_balance_transactions original
                    WHERE original.id = NEW.reversed_transaction_id
                      AND original.user_id = NEW.user_id;

                    IF delta IS NULL THEN
                        RAISE EXCEPTION
                            'Сторнируемая операция не найдена или относится к другому сотруднику'
                            USING ERRCODE = '23514';
                    END IF;
                END IF;

                IF COALESCE(current_balance, 0) + delta < 0 THEN
                    RAISE EXCEPTION
                        'Операция превышает доступный баланс удержаний'
                        USING ERRCODE = '23514';
                END IF;

                RETURN NEW;
            END;$$
        """.trimIndent())

        // Для неоплаченных старых расчётов сторнируем предварительные операции.
        // Сумма сторно отрицательная независимо от исходного знака старого REPAYMENT.
        val unpaidSalaryIds = SalaryRecordsTable.selectAll()
            .toList()
            .filter { it[SalaryRecordsTable.status].lowercase() != "paid" }
            .map { it[SalaryRecordsTable.id].value }
            .toSet()
        val balanceRows = EmployeeBalanceTransactionsTable.selectAll().toList()
        val alreadyReversedIds = balanceRows
            .mapNotNull { it[EmployeeBalanceTransactionsTable.reversedTransactionId] }
            .toSet()
        balanceRows
            .filter { row ->
                val salaryRecordId = row[EmployeeBalanceTransactionsTable.salaryRecordId]?.value
                val idempotencyKey = row[EmployeeBalanceTransactionsTable.idempotencyKey].orEmpty()
                val isOldPreviewOperation = salaryRecordId != null &&
                    idempotencyKey.startsWith("salary:$salaryRecordId:") &&
                    (idempotencyKey.endsWith(":withholding") || idempotencyKey.endsWith(":repayment"))
                salaryRecordId != null &&
                    salaryRecordId in unpaidSalaryIds &&
                    isOldPreviewOperation &&
                    row[EmployeeBalanceTransactionsTable.transactionType] in setOf("WITHHOLDING", "REPAYMENT") &&
                    row[EmployeeBalanceTransactionsTable.reversedTransactionId] == null &&
                    row[EmployeeBalanceTransactionsTable.id].value !in alreadyReversedIds
            }
            .forEachIndexed { index, original ->
                val originalId = original[EmployeeBalanceTransactionsTable.id].value
                val key = "salary:unpaid-migration:$originalId"
                val alreadyMigrated = EmployeeBalanceTransactionsTable.selectAll()
                    .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                    .limit(1)
                    .any()
                if (!alreadyMigrated) {
                    EmployeeBalanceTransactionsTable.insert {
                        it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                        it[EmployeeBalanceTransactionsTable.userId] =
                            original[EmployeeBalanceTransactionsTable.userId].value
                        it[EmployeeBalanceTransactionsTable.salaryRecordId] =
                            original[EmployeeBalanceTransactionsTable.salaryRecordId]
                        it[EmployeeBalanceTransactionsTable.transactionType] = "REVERSAL"
                        it[EmployeeBalanceTransactionsTable.amount] =
                            original[EmployeeBalanceTransactionsTable.amount].abs().negate()
                        it[EmployeeBalanceTransactionsTable.comment] =
                            "Отмена неподтверждённой операции предварительного расчёта"
                        it[EmployeeBalanceTransactionsTable.createdBy] =
                            original[EmployeeBalanceTransactionsTable.createdBy].value
                        it[EmployeeBalanceTransactionsTable.createdAt] =
                            System.currentTimeMillis() + index
                        it[EmployeeBalanceTransactionsTable.reversedTransactionId] = originalId
                        it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                    }
                }
            }

//        SchemaUtils.createMissingTablesAndColumns(
//            UsersTable, PositionsTable, ProjectsTable, PersonalTimesheetTasksTable,
//            PersonalTimesheetCategoriesTable, TimeEntriesTable, ExpensesTable,
//            IncomesTable,
//            VacationsTable, DayOffsTable, BusinessTripsTable,
//            NotificationsTable, ExpenseReceiptsTable, FcmTokensTable,
//            NotificationPreferencesTable, TelegramLinksTable,
//            RolesTable, RolePermissionsTable, UserPermissionOverridesTable,
//            TicketsTable, TicketRecipientsTable,
//            SalaryComponentsTable,
//            SalaryRecordsTable,
//            SessionsTable,
//            SubprojectsTable,
//            TnpaDocumentsTable,
//            EmployeeBalanceTransactionsTable,
//            ChatConversationsTable,
//            ChatConversationMembersTable,
//            ChatMessagesTable,
//            ChatAttachmentsTable,
//            TicketReceiptsTable
//        )

        exec("CREATE UNIQUE INDEX IF NOT EXISTS chat_member_conversation_user_uidx ON chat_conversation_members(conversation_id, user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_member_user_idx ON chat_conversation_members(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_conversation_created_idx ON chat_messages(conversation_id, created_at DESC)")
        exec("""
            CREATE TABLE IF NOT EXISTS chat_message_deliveries (
                id UUID PRIMARY KEY,
                message_id UUID NOT NULL REFERENCES chat_messages(id) ON DELETE CASCADE,
                user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                delivered_at BIGINT,
                read_at BIGINT,
                UNIQUE(message_id, user_id)
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_user_idx ON chat_message_deliveries(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_message_idx ON chat_message_deliveries(message_id)")

        // 💼 Затраты на реализацию проекта: отдельные записи, чтобы несколько добавлений суммировались.
        exec("""
            CREATE TABLE IF NOT EXISTS project_realization_costs (
                id UUID PRIMARY KEY,
                project_id UUID NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                amount DOUBLE PRECISION NOT NULL DEFAULT 0,
                comment TEXT NOT NULL DEFAULT '',
                date DATE NOT NULL,
                created_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_project_idx ON project_realization_costs(project_id)")
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_date_idx ON project_realization_costs(date)")

        // 🔐 Идемпотентно приводим таблицу настроек уведомлений к актуальной схеме.
        // Это защищает существующие БД, созданные до появления новых настроек.
        exec("""
            CREATE TABLE IF NOT EXISTS notification_preferences (
                id UUID PRIMARY KEY,
                user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
                trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_link_code VARCHAR(20) UNIQUE,
                telegram_linked_at BIGINT,
                telegram_chat_id VARCHAR(100) UNIQUE,
                telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                email VARCHAR(255) NOT NULL DEFAULT ''
            )
        """.trimIndent())
        exec("""
            ALTER TABLE notification_preferences
                ADD COLUMN IF NOT EXISTS trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
             ADD COLUMN IF NOT EXISTS chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_link_code VARCHAR(20),
                ADD COLUMN IF NOT EXISTS telegram_linked_at BIGINT,
                ADD COLUMN IF NOT EXISTS telegram_chat_id VARCHAR(100),
                ADD COLUMN IF NOT EXISTS telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS email VARCHAR(255) NOT NULL DEFAULT ''
        """.trimIndent())
        exec("ALTER TABLE notification_preferences DROP COLUMN IF EXISTS trip_telegram_broadcast, DROP COLUMN IF EXISTS expense_created_enabled")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_user_id ON notification_preferences(user_id)")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_link_code ON notification_preferences(telegram_link_code) WHERE telegram_link_code IS NOT NULL")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_chat_id ON notification_preferences(telegram_chat_id) WHERE telegram_chat_id IS NOT NULL")

        // Множественные чеки, приложенные к одному билету.
        // Существующие записи с одиночным receipt_path остаются совместимыми.
        exec("""
            CREATE TABLE IF NOT EXISTS ticket_receipts (
                id UUID PRIMARY KEY,
                ticket_id UUID NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
                image_url TEXT NOT NULL,
                uploaded_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS ticket_receipts_ticket_idx ON ticket_receipts(ticket_id)")

        // Служебный флаг автоматических расходов (в том числе суточных).
        // expense_scope остаётся GENERAL/DIRECTOR и продолжает управлять видимостью.
        exec("""
            ALTER TABLE expenses
                ADD COLUMN IF NOT EXISTS is_auto_generated BOOLEAN NOT NULL DEFAULT FALSE
        """.trimIndent())

        // Поля, появившиеся после первоначального создания таблицы командировок.
        exec("""
            ALTER TABLE business_trips
                ADD COLUMN IF NOT EXISTS purpose TEXT NOT NULL DEFAULT ''
        """.trimIndent())

        // 🔥 Миграция старых вариантов типа суточных в единый PER_DIEM.
        // Обновляем только значение типа — сами расходы, суммы и связи не затрагиваются.
        exec("UPDATE expenses SET type = 'PER_DIEM' WHERE LOWER(type) IN ('per_diem', 'perdiem')")

        // Помесячная история компонентов зарплаты. NULL-период сохраняет legacy-компоненты
        // с непрерывным действием от effective_from для обратной совместимости.
        exec("""
            ALTER TABLE salary_components
                ADD COLUMN IF NOT EXISTS period_year INTEGER,
                ADD COLUMN IF NOT EXISTS period_month INTEGER,
                ADD COLUMN IF NOT EXISTS source_component_id UUID,
                ADD COLUMN IF NOT EXISTS renew BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS comment_filter TEXT NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS piece_unit VARCHAR(16) NOT NULL DEFAULT 'ENTRY'
        """.trimIndent())
        exec("""
            CREATE UNIQUE INDEX IF NOT EXISTS salary_components_source_period_uidx
            ON salary_components(source_component_id, period_year, period_month)
            WHERE source_component_id IS NOT NULL
              AND period_year IS NOT NULL
              AND period_month IS NOT NULL
        """.trimIndent())

        // Append-only history of every successful salary calculation.
        exec("""
            CREATE TABLE IF NOT EXISTS payroll_calculation_history (
                id UUID PRIMARY KEY,
                salary_record_id UUID NOT NULL,
                employee_id UUID NOT NULL,
                employee_name VARCHAR(150) NOT NULL,
                calculated_by_id UUID,
                calculated_by_name VARCHAR(150) NOT NULL,
                period_year INTEGER NOT NULL,
                period_month INTEGER NOT NULL,
                total_amount DOUBLE PRECISION NOT NULL,
                created_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_created_idx ON payroll_calculation_history(created_at DESC)")
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_record_idx ON payroll_calculation_history(salary_record_id)")

        // Backfill legacy records exactly once, so deleting a history entry stays permanent.
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("""
            WITH backfill_marker AS (
                INSERT INTO application_migrations (key, applied_at)
                VALUES (
                    '2026-12-payroll-calculation-history-backfill',
                    (EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT
                )
                ON CONFLICT (key) DO NOTHING
                RETURNING key
            )
            INSERT INTO payroll_calculation_history (
                id, salary_record_id, employee_id, employee_name,
                calculated_by_id, calculated_by_name,
                period_year, period_month, total_amount, created_at
            )
            SELECT
                gen_random_uuid(), sr.id, sr.user_id, u.name,
                NULL, 'Неизвестно (старый расчёт)',
                sr.period_year, sr.period_month, sr.total_amount, sr.calculated_at
            FROM salary_records sr
            INNER JOIN users u ON u.id = sr.user_id
            CROSS JOIN backfill_marker
        """.trimIndent())

        // 🔥 Инициализируем дефолтные роли
        initDefaultRoles()
        ensureCompanyUser()

    }

    ensurePermissionCompatibilityMigration()
    ensureNotificationBroadcastPermissionMigration()
    ensurePersonalTimesheetDefaultIsUserScoped()
    ensureChatPermissionForExistingRoles()

    // 🆕 Инициализация Telegram Bot после подключения к БД:
    // polling и привязка по коду используют таблицы notification_preferences/telegram_links.
    TelegramService.init(
        token = System.getenv("TELEGRAM_BOT_TOKEN"),
        chatId = System.getenv("TELEGRAM_CHAT_ID")
    )

    // 📒 Запуск сервиса автоматического начисления суточных
    PerDiemService.startScheduler()

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }

    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 45.seconds
        maxFrameSize = 64 * 1024
        masking = false
    }

    install(CORS) {
        allowHost("138.16.177.245", schemes = listOf("http"))

        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        allowHeader("X-Session-Token")

        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
    }


    routing {
        // Legacy receipt URLs remain available only after authentication and
        // ownership/scope checks. Other uploaded files use their dedicated protected APIs.
        get("/uploads/{filePath...}") {
            val session = SessionManager.validate(call.request.headers["X-Session-Token"])
                ?: return@get call.respond(HttpStatusCode.Unauthorized, "Session expired")

            val relativePath = call.parameters.getAll("filePath")?.joinToString("/")
                ?.takeIf { it.isNotBlank() }
                ?: return@get call.respond(HttpStatusCode.NotFound)

            val storageUrl = "/uploads/$relativePath"
            val receiptAndExpense = transaction {
                val receipt = ExpenseReceiptsTable.selectAll()
                    .where { ExpenseReceiptsTable.imageUrl eq storageUrl }
                    .singleOrNull() ?: return@transaction null
                val expense = ExpensesTable.selectAll()
                    .where { ExpensesTable.id eq receipt[ExpenseReceiptsTable.expenseId].value }
                    .singleOrNull() ?: return@transaction null
                receipt to expense
            } ?: return@get call.respond(HttpStatusCode.NotFound)

            val expense = receiptAndExpense.second
            if (expense[ExpensesTable.deletedAt] != null) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            if (
                expense[ExpensesTable.expenseScope] == "DIRECTOR" &&
                !PermissionMiddleware.canView(session.userId, Permission.DIRECTOR_EXPENSES)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }
            if (
                expense[ExpensesTable.userId].value != session.userId &&
                !PermissionMiddleware.canView(session.userId, Permission.EXPENSES_ALL)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }

            val uploadsRoot = File("uploads").canonicalFile
            val file = File(uploadsRoot, relativePath).canonicalFile
            if (!file.toPath().startsWith(uploadsRoot.toPath()) || !file.isFile) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondFile(file)
        }

        get("/health") {
            call.respondText("{ \"status\": \"ok\", \"timestamp\": ${System.currentTimeMillis()} }")
        }
        authRoutes()
        dataRoutes()
        chatRoutes()
        platformRoutes()

        // 🆕 Раздача статики веб-клиента
        staticFiles("/", File("web-client/dist")) {
            default("index.html") // 🔥 Ключевой момент для SPA!
        }
    }
}

// ✅ Функция верхнего уровня (НЕ внутри module!)
private fun initDefaultRoles() {
    transaction {
        // 🎯 ТОЧНАЯ МАТРИЦА ПРАВ: permission -> V/C/E/D
        // V=canView, C=canCreate, E=canEdit, D=canDelete
        data class Actions(val v: Boolean, val c: Boolean, val e: Boolean, val d: Boolean)

        val rolesConfig = mapOf(
            "superadmin" to mapOf(
                "displayName" to "Супер-админ",
                "description" to "Полный доступ ко всему",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, true, true),
                    "payroll" to Actions(true, true, true, true),
                    "expenses_all" to Actions(true, true, true, true),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(true, true, true, true),
                    "vacations_all" to Actions(true, true, true, true),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, true, true),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, true, true, true),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, true, true, true),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "admin" to mapOf(
                "displayName" to "Администратор",
                "description" to "Управление проектами, сотрудниками и финансами",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, true, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, true, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, true, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "director" to mapOf(
                "displayName" to "Директор",
                "description" to "Просмотр аналитики и отчётов",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(true, false, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, false, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, false, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, false, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, false, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, false, false, false),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "tech" to mapOf(
                "displayName" to "Тех. отдел",
                "description" to "Доступ к табелям и техническим разделам",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "logist" to mapOf(
                "displayName" to "Логист",
                "description" to "Управление командировками",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "office" to mapOf(
                "displayName" to "Офис",
                "description" to "Доступ к проектной документации и офисным разделам",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "employee" to mapOf(
                "displayName" to "Сотрудник",
                "description" to "Только свои данные",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            )
        )
        val allPermissionKeys = Permission.entries.map { it.key }.toSet()

        // Создаём или обновляем роли
        rolesConfig.forEach { (roleName, config) ->
            @Suppress("UNCHECKED_CAST")
            val displayName = config["displayName"] as String
            @Suppress("UNCHECKED_CAST")
            val description = config["description"] as String
            @Suppress("UNCHECKED_CAST")
            val permissions = config["permissions"] as Map<String, Actions>
            // Начальные значения для всех permission. Существующие настройки администратора сохраняются.
            val completePermissions = allPermissionKeys.associateWith { permission ->
                permissions[permission] ?: Actions(false, false, false, false)
            }

            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()?.get(RolesTable.id)?.value
                ?: run {
                    val id = UUID.randomUUID()
                    RolesTable.insert {
                        it[RolesTable.id] = id
                        it[RolesTable.name] = roleName
                        it[RolesTable.displayName] = displayName
                        it[RolesTable.description] = description
                    }
                    id
                }

            // 🔄 Обновляем ВСЕ права (не только новые) — миграция
            completePermissions.forEach { (perm, actions) ->
                val existing = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                                (RolePermissionsTable.permission eq perm)
                    }.singleOrNull()

                if (existing == null) {
                    // Existing RBAC settings are administrator-owned. Seed only missing rows.
                    RolePermissionsTable.insert {
                        it[RolePermissionsTable.id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = perm
                        it[canView] = actions.v
                        it[canCreate] = actions.c
                        it[canEdit] = actions.e
                        it[canDelete] = actions.d
                    }
                }
            }
        }

        // Удаляем лишние permissions, которых нет в конфиге
        val validPermissions = allPermissionKeys

        // Находим все уникальные права в БД и удаляем те, которых нет в валидном списке
        val dbPermissions = RolePermissionsTable.selectAll()
            .map { it[RolePermissionsTable.permission] }
            .distinct()
        val permissionsToDelete = dbPermissions.filter { it !in validPermissions }

        // Удаляем устаревшие permissions по одной
        permissionsToDelete.forEach { perm ->
            RolePermissionsTable.deleteWhere {
                RolePermissionsTable.permission eq perm
            }
        }
    }

    // Сбрасываем весь кеш прав после обновления
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
    println("✅ Дефолтные роли инициализированы/обновлены с точной матрицей прав")
}
private fun ensureCompanyUser() {
    transaction {
        val exists = UsersTable.selectAll().where { UsersTable.login eq "proles_company" }.singleOrNull()
        if (exists == null) {
            UsersTable.insert {
                it[id] = UUID.randomUUID()
                it[email] = "proles.company@proles.local"
                it[login] = "proles_company"
                it[lastName] = "Proles"
                it[firstName] = "Company"
                it[name] = "Proles Company"
                it[passwordHash] = BCrypt.withDefaults().hashToString(12, UUID.randomUUID().toString().toCharArray())
                it[role] = "employee"
                it[position] = "Системный пользователь"
            }
            println("✅ Создан системный пользователь расходов: Proles Company")
        } else if (exists[UsersTable.name] != "Proles Company") {
            UsersTable.update({ UsersTable.login eq "proles_company" }) { it[name] = "Proles Company"; it[lastName] = "Proles"; it[firstName] = "Company" }
        }
    }
}

private object ApplicationMigrationsTable : Table("application_migrations") {
    val key = varchar("key", 150)
    val appliedAt = long("applied_at")
    override val primaryKey = PrimaryKey(key)
}

/**
 * One-time compatibility migration for permission keys introduced when access
 * checks were moved from role shortcuts to explicit RBAC permissions.
 */
private fun ensurePermissionCompatibilityMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-rbac-income-and-personal-timesheet"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        // Preserve the old "all incomes" visibility and finance-management actions
        // for custom roles that do not yet have the dedicated INCOMES permission.
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val hasIncomePermission = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!hasIncomePermission) {
                val legacyView = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                if (legacyView != null || legacyManage != null) {
                    RolePermissionsTable.insert {
                        it[id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = Permission.INCOMES.key
                        it[RolePermissionsTable.canView] = legacyView?.get(RolePermissionsTable.canView) ?: false
                        it[RolePermissionsTable.canCreate] = legacyManage?.get(RolePermissionsTable.canCreate) ?: false
                        it[RolePermissionsTable.canEdit] = legacyManage?.get(RolePermissionsTable.canEdit) ?: false
                        it[RolePermissionsTable.canDelete] = legacyManage?.get(RolePermissionsTable.canDelete) ?: false
                    }
                }
            }
        }

        // Preserve access for the existing administrative notification senders.
        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        // Preserve user-level income overrides where the old expense permissions
        // were used to control finance access.
        UsersTable.selectAll().forEach { userRow ->
            val userId = userRow[UsersTable.id].value
            val existingIncomeOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq userId) and
                        (UserPermissionOverridesTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!existingIncomeOverride) {
                val legacyView = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                val canView = legacyView?.get(UserPermissionOverridesTable.canView)
                val canCreate = legacyManage?.get(UserPermissionOverridesTable.canCreate)
                val canEdit = legacyManage?.get(UserPermissionOverridesTable.canEdit)
                val canDelete = legacyManage?.get(UserPermissionOverridesTable.canDelete)
                if (canView != null || canCreate != null || canEdit != null || canDelete != null) {
                    UserPermissionOverridesTable.insert {
                        it[id] = UUID.randomUUID()
                        it[UserPermissionOverridesTable.userId] = userId
                        it[UserPermissionOverridesTable.permission] = Permission.INCOMES.key
                        it[UserPermissionOverridesTable.canView] = canView
                        it[UserPermissionOverridesTable.canCreate] = canCreate
                        it[UserPermissionOverridesTable.canEdit] = canEdit
                        it[UserPermissionOverridesTable.canDelete] = canDelete
                    }
                }
            }
        }

        // Before RBAC existed, the personal timesheet was exposed by a login-only
        // exception. Migrate that exception once to a normal user permission.
        val legacyPersonalTimesheetUserId = UsersTable.selectAll()
            .where { UsersTable.login eq "a.ermashkevich" }
            .singleOrNull()
            ?.get(UsersTable.id)
            ?.value
        if (legacyPersonalTimesheetUserId != null) {
            val existingPersonalOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq legacyPersonalTimesheetUserId) and
                        (UserPermissionOverridesTable.permission eq Permission.PERSONAL_TIMESHEET.key)
                }
                .limit(1)
                .any()
            if (!existingPersonalOverride) {
                UserPermissionOverridesTable.insert {
                    it[id] = UUID.randomUUID()
                    it[UserPermissionOverridesTable.userId] = legacyPersonalTimesheetUserId
                    it[UserPermissionOverridesTable.permission] = Permission.PERSONAL_TIMESHEET.key
                    it[UserPermissionOverridesTable.canView] = true
                    it[UserPermissionOverridesTable.canCreate] = true
                    it[UserPermissionOverridesTable.canEdit] = true
                    it[UserPermissionOverridesTable.canDelete] = true
                }
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
}

/**
 * Existing built-in roles already have a NOTIFICATIONS row with create=false.
 * The generic event/broadcast endpoint is now protected by NOTIFICATIONS.create,
 * so grant that capability to the legacy administrative roles exactly once.
 */
private fun ensureNotificationBroadcastPermissionMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-notification-broadcast-permission"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

/**
 * Personal-timesheet access is user-specific, not a role-wide capability.
 * The legacy account receives a user override in the preceding compatibility migration.
 */
private fun ensurePersonalTimesheetDefaultIsUserScoped() {
    transaction {
        val migrationKey = "2026-12-personal-timesheet-user-scope"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        val superAdminRoleId = RolesTable.selectAll()
            .where { RolesTable.name eq "superadmin" }
            .singleOrNull()
            ?.get(RolesTable.id)
            ?.value
        if (superAdminRoleId != null) {
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq superAdminRoleId) and
                    (RolePermissionsTable.permission eq Permission.PERSONAL_TIMESHEET.key)
            }) {
                it[RolePermissionsTable.canView] = false
                it[RolePermissionsTable.canCreate] = false
                it[RolePermissionsTable.canEdit] = false
                it[RolePermissionsTable.canDelete] = false
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

private fun ensureChatPermissionForExistingRoles() {
    transaction {
        val chatPermission = Permission.CHAT.key
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val exists = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq chatPermission)
                }
                .limit(1)
                .any()
            if (!exists) {
                RolePermissionsTable.insert {
                    it[id] = UUID.randomUUID()
                    it[RolePermissionsTable.roleId] = roleId
                    it[RolePermissionsTable.permission] = chatPermission
                    it[RolePermissionsTable.canView] = true
                    it[RolePermissionsTable.canCreate] = true
                    it[RolePermissionsTable.canEdit] = true
                    it[RolePermissionsTable.canDelete] = true
                }
            }
        }
    }
}
}
        """.trimIndent())

        // Для неоплаченных старых расчётов сторнируем предварительные операции.
        // Сумма сторно отрицательная независимо от исходного знака старого REPAYMENT.
        val unpaidSalaryIds = SalaryRecordsTable.selectAll()
            .toList()
            .filter { it[SalaryRecordsTable.status].lowercase() != "paid" }
            .map { it[SalaryRecordsTable.id].value }
            .toSet()
        val balanceRows = EmployeeBalanceTransactionsTable.selectAll().toList()
        val alreadyReversedIds = balanceRows
            .mapNotNull { it[EmployeeBalanceTransactionsTable.reversedTransactionId] }
            .toSet()
        balanceRows
            .filter { row ->
                val salaryRecordId = row[EmployeeBalanceTransactionsTable.salaryRecordId]?.value
                val idempotencyKey = row[EmployeeBalanceTransactionsTable.idempotencyKey].orEmpty()
                val isOldPreviewOperation = salaryRecordId != null &&
                    idempotencyKey.startsWith("salary:$salaryRecordId:") &&
                    (idempotencyKey.endsWith(":withholding") || idempotencyKey.endsWith(":repayment"))
                salaryRecordId != null &&
                    salaryRecordId in unpaidSalaryIds &&
                    isOldPreviewOperation &&
                    row[EmployeeBalanceTransactionsTable.transactionType] in setOf("WITHHOLDING", "REPAYMENT") &&
                    row[EmployeeBalanceTransactionsTable.reversedTransactionId] == null &&
                    row[EmployeeBalanceTransactionsTable.id].value !in alreadyReversedIds
            }
            .forEachIndexed { index, original ->
                val originalId = original[EmployeeBalanceTransactionsTable.id].value
                val key = "salary:unpaid-migration:$originalId"
                val alreadyMigrated = EmployeeBalanceTransactionsTable.selectAll()
                    .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                    .limit(1)
                    .any()
                if (!alreadyMigrated) {
                    EmployeeBalanceTransactionsTable.insert {
                        it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                        it[EmployeeBalanceTransactionsTable.userId] =
                            original[EmployeeBalanceTransactionsTable.userId].value
                        it[EmployeeBalanceTransactionsTable.salaryRecordId] =
                            original[EmployeeBalanceTransactionsTable.salaryRecordId]
                        it[EmployeeBalanceTransactionsTable.transactionType] = "REVERSAL"
                        it[EmployeeBalanceTransactionsTable.amount] =
                            original[EmployeeBalanceTransactionsTable.amount].abs().negate()
                        it[EmployeeBalanceTransactionsTable.comment] =
                            "Отмена неподтверждённой операции предварительного расчёта"
                        it[EmployeeBalanceTransactionsTable.createdBy] =
                            original[EmployeeBalanceTransactionsTable.createdBy].value
                        it[EmployeeBalanceTransactionsTable.createdAt] =
                            System.currentTimeMillis() + index
                        it[EmployeeBalanceTransactionsTable.reversedTransactionId] = originalId
                        it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                    }
                }
            }

//        SchemaUtils.createMissingTablesAndColumns(
//            UsersTable, PositionsTable, ProjectsTable, PersonalTimesheetTasksTable,
//            PersonalTimesheetCategoriesTable, TimeEntriesTable, ExpensesTable,
//            IncomesTable,
//            VacationsTable, DayOffsTable, BusinessTripsTable,
//            NotificationsTable, ExpenseReceiptsTable, FcmTokensTable,
//            NotificationPreferencesTable, TelegramLinksTable,
//            RolesTable, RolePermissionsTable, UserPermissionOverridesTable,
//            TicketsTable, TicketRecipientsTable,
//            SalaryComponentsTable,
//            SalaryRecordsTable,
//            SessionsTable,
//            SubprojectsTable,
//            TnpaDocumentsTable,
//            EmployeeBalanceTransactionsTable,
//            ChatConversationsTable,
//            ChatConversationMembersTable,
//            ChatMessagesTable,
//            ChatAttachmentsTable,
//            TicketReceiptsTable
//        )

        exec("CREATE UNIQUE INDEX IF NOT EXISTS chat_member_conversation_user_uidx ON chat_conversation_members(conversation_id, user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_member_user_idx ON chat_conversation_members(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_conversation_created_idx ON chat_messages(conversation_id, created_at DESC)")
        exec("""
            CREATE TABLE IF NOT EXISTS chat_message_deliveries (
                id UUID PRIMARY KEY,
                message_id UUID NOT NULL REFERENCES chat_messages(id) ON DELETE CASCADE,
                user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                delivered_at BIGINT,
                read_at BIGINT,
                UNIQUE(message_id, user_id)
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_user_idx ON chat_message_deliveries(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_message_idx ON chat_message_deliveries(message_id)")

        // 💼 Затраты на реализацию проекта: отдельные записи, чтобы несколько добавлений суммировались.
        exec("""
            CREATE TABLE IF NOT EXISTS project_realization_costs (
                id UUID PRIMARY KEY,
                project_id UUID NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                amount DOUBLE PRECISION NOT NULL DEFAULT 0,
                comment TEXT NOT NULL DEFAULT '',
                date DATE NOT NULL,
                created_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_project_idx ON project_realization_costs(project_id)")
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_date_idx ON project_realization_costs(date)")

        // 🔐 Идемпотентно приводим таблицу настроек уведомлений к актуальной схеме.
        // Это защищает существующие БД, созданные до появления новых настроек.
        exec("""
            CREATE TABLE IF NOT EXISTS notification_preferences (
                id UUID PRIMARY KEY,
                user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
                trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_link_code VARCHAR(20) UNIQUE,
                telegram_linked_at BIGINT,
                telegram_chat_id VARCHAR(100) UNIQUE,
                telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                email VARCHAR(255) NOT NULL DEFAULT ''
            )
        """.trimIndent())
        exec("""
            ALTER TABLE notification_preferences
                ADD COLUMN IF NOT EXISTS trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
             ADD COLUMN IF NOT EXISTS chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_link_code VARCHAR(20),
                ADD COLUMN IF NOT EXISTS telegram_linked_at BIGINT,
                ADD COLUMN IF NOT EXISTS telegram_chat_id VARCHAR(100),
                ADD COLUMN IF NOT EXISTS telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS email VARCHAR(255) NOT NULL DEFAULT ''
        """.trimIndent())
        exec("ALTER TABLE notification_preferences DROP COLUMN IF EXISTS trip_telegram_broadcast, DROP COLUMN IF EXISTS expense_created_enabled")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_user_id ON notification_preferences(user_id)")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_link_code ON notification_preferences(telegram_link_code) WHERE telegram_link_code IS NOT NULL")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_chat_id ON notification_preferences(telegram_chat_id) WHERE telegram_chat_id IS NOT NULL")

        // Множественные чеки, приложенные к одному билету.
        // Существующие записи с одиночным receipt_path остаются совместимыми.
        exec("""
            CREATE TABLE IF NOT EXISTS ticket_receipts (
                id UUID PRIMARY KEY,
                ticket_id UUID NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
                image_url TEXT NOT NULL,
                uploaded_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS ticket_receipts_ticket_idx ON ticket_receipts(ticket_id)")

        // Служебный флаг автоматических расходов (в том числе суточных).
        // expense_scope остаётся GENERAL/DIRECTOR и продолжает управлять видимостью.
        exec("""
            ALTER TABLE expenses
                ADD COLUMN IF NOT EXISTS is_auto_generated BOOLEAN NOT NULL DEFAULT FALSE
        """.trimIndent())

        // Поля, появившиеся после первоначального создания таблицы командировок.
        exec("""
            ALTER TABLE business_trips
                ADD COLUMN IF NOT EXISTS purpose TEXT NOT NULL DEFAULT ''
        """.trimIndent())

        // 🔥 Миграция старых вариантов типа суточных в единый PER_DIEM.
        // Обновляем только значение типа — сами расходы, суммы и связи не затрагиваются.
        exec("UPDATE expenses SET type = 'PER_DIEM' WHERE LOWER(type) IN ('per_diem', 'perdiem')")

        // Помесячная история компонентов зарплаты. NULL-период сохраняет legacy-компоненты
        // с непрерывным действием от effective_from для обратной совместимости.
        exec("""
            ALTER TABLE salary_components
                ADD COLUMN IF NOT EXISTS period_year INTEGER,
                ADD COLUMN IF NOT EXISTS period_month INTEGER,
                ADD COLUMN IF NOT EXISTS source_component_id UUID,
                ADD COLUMN IF NOT EXISTS renew BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS comment_filter TEXT NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS piece_unit VARCHAR(16) NOT NULL DEFAULT 'ENTRY'
        """.trimIndent())
        exec("""
            CREATE UNIQUE INDEX IF NOT EXISTS salary_components_source_period_uidx
            ON salary_components(source_component_id, period_year, period_month)
            WHERE source_component_id IS NOT NULL
              AND period_year IS NOT NULL
              AND period_month IS NOT NULL
        """.trimIndent())

        // Append-only history of every successful salary calculation.
        exec("""
            CREATE TABLE IF NOT EXISTS payroll_calculation_history (
                id UUID PRIMARY KEY,
                salary_record_id UUID NOT NULL,
                employee_id UUID NOT NULL,
                employee_name VARCHAR(150) NOT NULL,
                calculated_by_id UUID,
                calculated_by_name VARCHAR(150) NOT NULL,
                period_year INTEGER NOT NULL,
                period_month INTEGER NOT NULL,
                total_amount DOUBLE PRECISION NOT NULL,
                created_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_created_idx ON payroll_calculation_history(created_at DESC)")
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_record_idx ON payroll_calculation_history(salary_record_id)")

        // Backfill legacy records exactly once, so deleting a history entry stays permanent.
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("""
            WITH backfill_marker AS (
                INSERT INTO application_migrations (key, applied_at)
                VALUES (
                    '2026-12-payroll-calculation-history-backfill',
                    (EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT
                )
                ON CONFLICT (key) DO NOTHING
                RETURNING key
            )
            INSERT INTO payroll_calculation_history (
                id, salary_record_id, employee_id, employee_name,
                calculated_by_id, calculated_by_name,
                period_year, period_month, total_amount, created_at
            )
            SELECT
                gen_random_uuid(), sr.id, sr.user_id, u.name,
                NULL, 'Неизвестно (старый расчёт)',
                sr.period_year, sr.period_month, sr.total_amount, sr.calculated_at
            FROM salary_records sr
            INNER JOIN users u ON u.id = sr.user_id
            CROSS JOIN backfill_marker
        """.trimIndent())

        // 🔥 Инициализируем дефолтные роли
        initDefaultRoles()
        ensureCompanyUser()

    }

    ensurePermissionCompatibilityMigration()
    ensureNotificationBroadcastPermissionMigration()
    ensurePersonalTimesheetDefaultIsUserScoped()
    ensureChatPermissionForExistingRoles()

    // 🆕 Инициализация Telegram Bot после подключения к БД:
    // polling и привязка по коду используют таблицы notification_preferences/telegram_links.
    TelegramService.init(
        token = System.getenv("TELEGRAM_BOT_TOKEN"),
        chatId = System.getenv("TELEGRAM_CHAT_ID")
    )

    // 📒 Запуск сервиса автоматического начисления суточных
    PerDiemService.startScheduler()

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }

    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 45.seconds
        maxFrameSize = 64 * 1024
        masking = false
    }

    install(CORS) {
        allowHost("138.16.177.245", schemes = listOf("http"))

        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        allowHeader("X-Session-Token")

        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
    }


    routing {
        // Legacy receipt URLs remain available only after authentication and
        // ownership/scope checks. Other uploaded files use their dedicated protected APIs.
        get("/uploads/{filePath...}") {
            val session = SessionManager.validate(call.request.headers["X-Session-Token"])
                ?: return@get call.respond(HttpStatusCode.Unauthorized, "Session expired")

            val relativePath = call.parameters.getAll("filePath")?.joinToString("/")
                ?.takeIf { it.isNotBlank() }
                ?: return@get call.respond(HttpStatusCode.NotFound)

            val storageUrl = "/uploads/$relativePath"
            val receiptAndExpense = transaction {
                val receipt = ExpenseReceiptsTable.selectAll()
                    .where { ExpenseReceiptsTable.imageUrl eq storageUrl }
                    .singleOrNull() ?: return@transaction null
                val expense = ExpensesTable.selectAll()
                    .where { ExpensesTable.id eq receipt[ExpenseReceiptsTable.expenseId].value }
                    .singleOrNull() ?: return@transaction null
                receipt to expense
            } ?: return@get call.respond(HttpStatusCode.NotFound)

            val expense = receiptAndExpense.second
            if (expense[ExpensesTable.deletedAt] != null) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            if (
                expense[ExpensesTable.expenseScope] == "DIRECTOR" &&
                !PermissionMiddleware.canView(session.userId, Permission.DIRECTOR_EXPENSES)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }
            if (
                expense[ExpensesTable.userId].value != session.userId &&
                !PermissionMiddleware.canView(session.userId, Permission.EXPENSES_ALL)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }

            val uploadsRoot = File("uploads").canonicalFile
            val file = File(uploadsRoot, relativePath).canonicalFile
            if (!file.toPath().startsWith(uploadsRoot.toPath()) || !file.isFile) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondFile(file)
        }

        get("/health") {
            call.respondText("{ \"status\": \"ok\", \"timestamp\": ${System.currentTimeMillis()} }")
        }
        authRoutes()
        dataRoutes()
        chatRoutes()
        platformRoutes()

        // 🆕 Раздача статики веб-клиента
        staticFiles("/", File("web-client/dist")) {
            default("index.html") // 🔥 Ключевой момент для SPA!
        }
    }
}

// ✅ Функция верхнего уровня (НЕ внутри module!)
private fun initDefaultRoles() {
    transaction {
        // 🎯 ТОЧНАЯ МАТРИЦА ПРАВ: permission -> V/C/E/D
        // V=canView, C=canCreate, E=canEdit, D=canDelete
        data class Actions(val v: Boolean, val c: Boolean, val e: Boolean, val d: Boolean)

        val rolesConfig = mapOf(
            "superadmin" to mapOf(
                "displayName" to "Супер-админ",
                "description" to "Полный доступ ко всему",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, true, true),
                    "payroll" to Actions(true, true, true, true),
                    "expenses_all" to Actions(true, true, true, true),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(true, true, true, true),
                    "vacations_all" to Actions(true, true, true, true),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, true, true),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, true, true, true),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, true, true, true),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "admin" to mapOf(
                "displayName" to "Администратор",
                "description" to "Управление проектами, сотрудниками и финансами",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, true, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, true, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, true, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "director" to mapOf(
                "displayName" to "Директор",
                "description" to "Просмотр аналитики и отчётов",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(true, false, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, false, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, false, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, false, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, false, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, false, false, false),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "tech" to mapOf(
                "displayName" to "Тех. отдел",
                "description" to "Доступ к табелям и техническим разделам",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "logist" to mapOf(
                "displayName" to "Логист",
                "description" to "Управление командировками",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "office" to mapOf(
                "displayName" to "Офис",
                "description" to "Доступ к проектной документации и офисным разделам",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "employee" to mapOf(
                "displayName" to "Сотрудник",
                "description" to "Только свои данные",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            )
        )
        val allPermissionKeys = Permission.entries.map { it.key }.toSet()

        // Создаём или обновляем роли
        rolesConfig.forEach { (roleName, config) ->
            @Suppress("UNCHECKED_CAST")
            val displayName = config["displayName"] as String
            @Suppress("UNCHECKED_CAST")
            val description = config["description"] as String
            @Suppress("UNCHECKED_CAST")
            val permissions = config["permissions"] as Map<String, Actions>
            // Начальные значения для всех permission. Существующие настройки администратора сохраняются.
            val completePermissions = allPermissionKeys.associateWith { permission ->
                permissions[permission] ?: Actions(false, false, false, false)
            }

            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()?.get(RolesTable.id)?.value
                ?: run {
                    val id = UUID.randomUUID()
                    RolesTable.insert {
                        it[RolesTable.id] = id
                        it[RolesTable.name] = roleName
                        it[RolesTable.displayName] = displayName
                        it[RolesTable.description] = description
                    }
                    id
                }

            // 🔄 Обновляем ВСЕ права (не только новые) — миграция
            completePermissions.forEach { (perm, actions) ->
                val existing = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                                (RolePermissionsTable.permission eq perm)
                    }.singleOrNull()

                if (existing == null) {
                    // Existing RBAC settings are administrator-owned. Seed only missing rows.
                    RolePermissionsTable.insert {
                        it[RolePermissionsTable.id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = perm
                        it[canView] = actions.v
                        it[canCreate] = actions.c
                        it[canEdit] = actions.e
                        it[canDelete] = actions.d
                    }
                }
            }
        }

        // Удаляем лишние permissions, которых нет в конфиге
        val validPermissions = allPermissionKeys

        // Находим все уникальные права в БД и удаляем те, которых нет в валидном списке
        val dbPermissions = RolePermissionsTable.selectAll()
            .map { it[RolePermissionsTable.permission] }
            .distinct()
        val permissionsToDelete = dbPermissions.filter { it !in validPermissions }

        // Удаляем устаревшие permissions по одной
        permissionsToDelete.forEach { perm ->
            RolePermissionsTable.deleteWhere {
                RolePermissionsTable.permission eq perm
            }
        }
    }

    // Сбрасываем весь кеш прав после обновления
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
    println("✅ Дефолтные роли инициализированы/обновлены с точной матрицей прав")
}
private fun ensureCompanyUser() {
    transaction {
        val exists = UsersTable.selectAll().where { UsersTable.login eq "proles_company" }.singleOrNull()
        if (exists == null) {
            UsersTable.insert {
                it[id] = UUID.randomUUID()
                it[email] = "proles.company@proles.local"
                it[login] = "proles_company"
                it[lastName] = "Proles"
                it[firstName] = "Company"
                it[name] = "Proles Company"
                it[passwordHash] = BCrypt.withDefaults().hashToString(12, UUID.randomUUID().toString().toCharArray())
                it[role] = "employee"
                it[position] = "Системный пользователь"
            }
            println("✅ Создан системный пользователь расходов: Proles Company")
        } else if (exists[UsersTable.name] != "Proles Company") {
            UsersTable.update({ UsersTable.login eq "proles_company" }) { it[name] = "Proles Company"; it[lastName] = "Proles"; it[firstName] = "Company" }
        }
    }
}

private object ApplicationMigrationsTable : Table("application_migrations") {
    val key = varchar("key", 150)
    val appliedAt = long("applied_at")
    override val primaryKey = PrimaryKey(key)
}

/**
 * One-time compatibility migration for permission keys introduced when access
 * checks were moved from role shortcuts to explicit RBAC permissions.
 */
private fun ensurePermissionCompatibilityMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-rbac-income-and-personal-timesheet"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        // Preserve the old "all incomes" visibility and finance-management actions
        // for custom roles that do not yet have the dedicated INCOMES permission.
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val hasIncomePermission = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!hasIncomePermission) {
                val legacyView = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                if (legacyView != null || legacyManage != null) {
                    RolePermissionsTable.insert {
                        it[id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = Permission.INCOMES.key
                        it[RolePermissionsTable.canView] = legacyView?.get(RolePermissionsTable.canView) ?: false
                        it[RolePermissionsTable.canCreate] = legacyManage?.get(RolePermissionsTable.canCreate) ?: false
                        it[RolePermissionsTable.canEdit] = legacyManage?.get(RolePermissionsTable.canEdit) ?: false
                        it[RolePermissionsTable.canDelete] = legacyManage?.get(RolePermissionsTable.canDelete) ?: false
                    }
                }
            }
        }

        // Preserve access for the existing administrative notification senders.
        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        // Preserve user-level income overrides where the old expense permissions
        // were used to control finance access.
        UsersTable.selectAll().forEach { userRow ->
            val userId = userRow[UsersTable.id].value
            val existingIncomeOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq userId) and
                        (UserPermissionOverridesTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!existingIncomeOverride) {
                val legacyView = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                val canView = legacyView?.get(UserPermissionOverridesTable.canView)
                val canCreate = legacyManage?.get(UserPermissionOverridesTable.canCreate)
                val canEdit = legacyManage?.get(UserPermissionOverridesTable.canEdit)
                val canDelete = legacyManage?.get(UserPermissionOverridesTable.canDelete)
                if (canView != null || canCreate != null || canEdit != null || canDelete != null) {
                    UserPermissionOverridesTable.insert {
                        it[id] = UUID.randomUUID()
                        it[UserPermissionOverridesTable.userId] = userId
                        it[UserPermissionOverridesTable.permission] = Permission.INCOMES.key
                        it[UserPermissionOverridesTable.canView] = canView
                        it[UserPermissionOverridesTable.canCreate] = canCreate
                        it[UserPermissionOverridesTable.canEdit] = canEdit
                        it[UserPermissionOverridesTable.canDelete] = canDelete
                    }
                }
            }
        }

        // Before RBAC existed, the personal timesheet was exposed by a login-only
        // exception. Migrate that exception once to a normal user permission.
        val legacyPersonalTimesheetUserId = UsersTable.selectAll()
            .where { UsersTable.login eq "a.ermashkevich" }
            .singleOrNull()
            ?.get(UsersTable.id)
            ?.value
        if (legacyPersonalTimesheetUserId != null) {
            val existingPersonalOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq legacyPersonalTimesheetUserId) and
                        (UserPermissionOverridesTable.permission eq Permission.PERSONAL_TIMESHEET.key)
                }
                .limit(1)
                .any()
            if (!existingPersonalOverride) {
                UserPermissionOverridesTable.insert {
                    it[id] = UUID.randomUUID()
                    it[UserPermissionOverridesTable.userId] = legacyPersonalTimesheetUserId
                    it[UserPermissionOverridesTable.permission] = Permission.PERSONAL_TIMESHEET.key
                    it[UserPermissionOverridesTable.canView] = true
                    it[UserPermissionOverridesTable.canCreate] = true
                    it[UserPermissionOverridesTable.canEdit] = true
                    it[UserPermissionOverridesTable.canDelete] = true
                }
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
}

/**
 * Existing built-in roles already have a NOTIFICATIONS row with create=false.
 * The generic event/broadcast endpoint is now protected by NOTIFICATIONS.create,
 * so grant that capability to the legacy administrative roles exactly once.
 */
private fun ensureNotificationBroadcastPermissionMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-notification-broadcast-permission"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

/**
 * Personal-timesheet access is user-specific, not a role-wide capability.
 * The legacy account receives a user override in the preceding compatibility migration.
 */
private fun ensurePersonalTimesheetDefaultIsUserScoped() {
    transaction {
        val migrationKey = "2026-12-personal-timesheet-user-scope"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        val superAdminRoleId = RolesTable.selectAll()
            .where { RolesTable.name eq "superadmin" }
            .singleOrNull()
            ?.get(RolesTable.id)
            ?.value
        if (superAdminRoleId != null) {
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq superAdminRoleId) and
                    (RolePermissionsTable.permission eq Permission.PERSONAL_TIMESHEET.key)
            }) {
                it[RolePermissionsTable.canView] = false
                it[RolePermissionsTable.canCreate] = false
                it[RolePermissionsTable.canEdit] = false
                it[RolePermissionsTable.canDelete] = false
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

private fun ensureChatPermissionForExistingRoles() {
    transaction {
        val chatPermission = Permission.CHAT.key
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val exists = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq chatPermission)
                }
                .limit(1)
                .any()
            if (!exists) {
                RolePermissionsTable.insert {
                    it[id] = UUID.randomUUID()
                    it[RolePermissionsTable.roleId] = roleId
                    it[RolePermissionsTable.permission] = chatPermission
                    it[RolePermissionsTable.canView] = true
                    it[RolePermissionsTable.canCreate] = true
                    it[RolePermissionsTable.canEdit] = true
                    it[RolePermissionsTable.canDelete] = true
                }
            }
        }
    }
}
}${'
                current_balance NUMERIC(14, 2);
                delta NUMERIC(14, 2);
            BEGIN
                PERFORM 1
                  FROM users
                 WHERE id = NEW.user_id
                 FOR UPDATE;

                SELECT balance
                  INTO current_balance
                  FROM employee_balances
                 WHERE user_id = NEW.user_id;

                delta := CASE NEW.transaction_type
                    WHEN 'WITHHOLDING' THEN NEW.amount
                    WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                    WHEN 'REPAYMENT' THEN -ABS(NEW.amount)
                    WHEN 'ADJUSTMENT_DECREASE' THEN -ABS(NEW.amount)
                    WHEN 'REVERSAL' THEN 0
                    ELSE 0
                END;

                IF NEW.transaction_type = 'REVERSAL' THEN
                    SELECT CASE original.transaction_type
                        WHEN 'WITHHOLDING' THEN NEW.amount
                        WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                        WHEN 'REPAYMENT' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        WHEN 'ADJUSTMENT_DECREASE' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        ELSE 0
                    END
                    INTO delta
                    FROM employee_balance_transactions original
                    WHERE original.id = NEW.reversed_transaction_id
                      AND original.user_id = NEW.user_id;

                    IF delta IS NULL THEN
                        RAISE EXCEPTION
                            'Сторнируемая операция не найдена или относится к другому сотруднику'
                            USING ERRCODE = '23514';
                    END IF;
                END IF;

                IF COALESCE(current_balance, 0) + delta < 0 THEN
                    RAISE EXCEPTION
                        'Операция превышает доступный баланс удержаний'
                        USING ERRCODE = '23514';
                END IF;

                RETURN NEW;
            END;$$
        """.trimIndent())

        // Для неоплаченных старых расчётов сторнируем предварительные операции.
        // Сумма сторно отрицательная независимо от исходного знака старого REPAYMENT.
        val unpaidSalaryIds = SalaryRecordsTable.selectAll()
            .toList()
            .filter { it[SalaryRecordsTable.status].lowercase() != "paid" }
            .map { it[SalaryRecordsTable.id].value }
            .toSet()
        val balanceRows = EmployeeBalanceTransactionsTable.selectAll().toList()
        val alreadyReversedIds = balanceRows
            .mapNotNull { it[EmployeeBalanceTransactionsTable.reversedTransactionId] }
            .toSet()
        balanceRows
            .filter { row ->
                val salaryRecordId = row[EmployeeBalanceTransactionsTable.salaryRecordId]?.value
                val idempotencyKey = row[EmployeeBalanceTransactionsTable.idempotencyKey].orEmpty()
                val isOldPreviewOperation = salaryRecordId != null &&
                    idempotencyKey.startsWith("salary:$salaryRecordId:") &&
                    (idempotencyKey.endsWith(":withholding") || idempotencyKey.endsWith(":repayment"))
                salaryRecordId != null &&
                    salaryRecordId in unpaidSalaryIds &&
                    isOldPreviewOperation &&
                    row[EmployeeBalanceTransactionsTable.transactionType] in setOf("WITHHOLDING", "REPAYMENT") &&
                    row[EmployeeBalanceTransactionsTable.reversedTransactionId] == null &&
                    row[EmployeeBalanceTransactionsTable.id].value !in alreadyReversedIds
            }
            .forEachIndexed { index, original ->
                val originalId = original[EmployeeBalanceTransactionsTable.id].value
                val key = "salary:unpaid-migration:$originalId"
                val alreadyMigrated = EmployeeBalanceTransactionsTable.selectAll()
                    .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                    .limit(1)
                    .any()
                if (!alreadyMigrated) {
                    EmployeeBalanceTransactionsTable.insert {
                        it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                        it[EmployeeBalanceTransactionsTable.userId] =
                            original[EmployeeBalanceTransactionsTable.userId].value
                        it[EmployeeBalanceTransactionsTable.salaryRecordId] =
                            original[EmployeeBalanceTransactionsTable.salaryRecordId]
                        it[EmployeeBalanceTransactionsTable.transactionType] = "REVERSAL"
                        it[EmployeeBalanceTransactionsTable.amount] =
                            original[EmployeeBalanceTransactionsTable.amount].abs().negate()
                        it[EmployeeBalanceTransactionsTable.comment] =
                            "Отмена неподтверждённой операции предварительного расчёта"
                        it[EmployeeBalanceTransactionsTable.createdBy] =
                            original[EmployeeBalanceTransactionsTable.createdBy].value
                        it[EmployeeBalanceTransactionsTable.createdAt] =
                            System.currentTimeMillis() + index
                        it[EmployeeBalanceTransactionsTable.reversedTransactionId] = originalId
                        it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                    }
                }
            }

//        SchemaUtils.createMissingTablesAndColumns(
//            UsersTable, PositionsTable, ProjectsTable, PersonalTimesheetTasksTable,
//            PersonalTimesheetCategoriesTable, TimeEntriesTable, ExpensesTable,
//            IncomesTable,
//            VacationsTable, DayOffsTable, BusinessTripsTable,
//            NotificationsTable, ExpenseReceiptsTable, FcmTokensTable,
//            NotificationPreferencesTable, TelegramLinksTable,
//            RolesTable, RolePermissionsTable, UserPermissionOverridesTable,
//            TicketsTable, TicketRecipientsTable,
//            SalaryComponentsTable,
//            SalaryRecordsTable,
//            SessionsTable,
//            SubprojectsTable,
//            TnpaDocumentsTable,
//            EmployeeBalanceTransactionsTable,
//            ChatConversationsTable,
//            ChatConversationMembersTable,
//            ChatMessagesTable,
//            ChatAttachmentsTable,
//            TicketReceiptsTable
//        )

        exec("CREATE UNIQUE INDEX IF NOT EXISTS chat_member_conversation_user_uidx ON chat_conversation_members(conversation_id, user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_member_user_idx ON chat_conversation_members(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_conversation_created_idx ON chat_messages(conversation_id, created_at DESC)")
        exec("""
            CREATE TABLE IF NOT EXISTS chat_message_deliveries (
                id UUID PRIMARY KEY,
                message_id UUID NOT NULL REFERENCES chat_messages(id) ON DELETE CASCADE,
                user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                delivered_at BIGINT,
                read_at BIGINT,
                UNIQUE(message_id, user_id)
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_user_idx ON chat_message_deliveries(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_message_idx ON chat_message_deliveries(message_id)")

        // 💼 Затраты на реализацию проекта: отдельные записи, чтобы несколько добавлений суммировались.
        exec("""
            CREATE TABLE IF NOT EXISTS project_realization_costs (
                id UUID PRIMARY KEY,
                project_id UUID NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                amount DOUBLE PRECISION NOT NULL DEFAULT 0,
                comment TEXT NOT NULL DEFAULT '',
                date DATE NOT NULL,
                created_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_project_idx ON project_realization_costs(project_id)")
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_date_idx ON project_realization_costs(date)")

        // 🔐 Идемпотентно приводим таблицу настроек уведомлений к актуальной схеме.
        // Это защищает существующие БД, созданные до появления новых настроек.
        exec("""
            CREATE TABLE IF NOT EXISTS notification_preferences (
                id UUID PRIMARY KEY,
                user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
                trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_link_code VARCHAR(20) UNIQUE,
                telegram_linked_at BIGINT,
                telegram_chat_id VARCHAR(100) UNIQUE,
                telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                email VARCHAR(255) NOT NULL DEFAULT ''
            )
        """.trimIndent())
        exec("""
            ALTER TABLE notification_preferences
                ADD COLUMN IF NOT EXISTS trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
             ADD COLUMN IF NOT EXISTS chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_link_code VARCHAR(20),
                ADD COLUMN IF NOT EXISTS telegram_linked_at BIGINT,
                ADD COLUMN IF NOT EXISTS telegram_chat_id VARCHAR(100),
                ADD COLUMN IF NOT EXISTS telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS email VARCHAR(255) NOT NULL DEFAULT ''
        """.trimIndent())
        exec("ALTER TABLE notification_preferences DROP COLUMN IF EXISTS trip_telegram_broadcast, DROP COLUMN IF EXISTS expense_created_enabled")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_user_id ON notification_preferences(user_id)")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_link_code ON notification_preferences(telegram_link_code) WHERE telegram_link_code IS NOT NULL")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_chat_id ON notification_preferences(telegram_chat_id) WHERE telegram_chat_id IS NOT NULL")

        // Множественные чеки, приложенные к одному билету.
        // Существующие записи с одиночным receipt_path остаются совместимыми.
        exec("""
            CREATE TABLE IF NOT EXISTS ticket_receipts (
                id UUID PRIMARY KEY,
                ticket_id UUID NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
                image_url TEXT NOT NULL,
                uploaded_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS ticket_receipts_ticket_idx ON ticket_receipts(ticket_id)")

        // Служебный флаг автоматических расходов (в том числе суточных).
        // expense_scope остаётся GENERAL/DIRECTOR и продолжает управлять видимостью.
        exec("""
            ALTER TABLE expenses
                ADD COLUMN IF NOT EXISTS is_auto_generated BOOLEAN NOT NULL DEFAULT FALSE
        """.trimIndent())

        // Поля, появившиеся после первоначального создания таблицы командировок.
        exec("""
            ALTER TABLE business_trips
                ADD COLUMN IF NOT EXISTS purpose TEXT NOT NULL DEFAULT ''
        """.trimIndent())

        // 🔥 Миграция старых вариантов типа суточных в единый PER_DIEM.
        // Обновляем только значение типа — сами расходы, суммы и связи не затрагиваются.
        exec("UPDATE expenses SET type = 'PER_DIEM' WHERE LOWER(type) IN ('per_diem', 'perdiem')")

        // Помесячная история компонентов зарплаты. NULL-период сохраняет legacy-компоненты
        // с непрерывным действием от effective_from для обратной совместимости.
        exec("""
            ALTER TABLE salary_components
                ADD COLUMN IF NOT EXISTS period_year INTEGER,
                ADD COLUMN IF NOT EXISTS period_month INTEGER,
                ADD COLUMN IF NOT EXISTS source_component_id UUID,
                ADD COLUMN IF NOT EXISTS renew BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS comment_filter TEXT NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS piece_unit VARCHAR(16) NOT NULL DEFAULT 'ENTRY'
        """.trimIndent())
        exec("""
            CREATE UNIQUE INDEX IF NOT EXISTS salary_components_source_period_uidx
            ON salary_components(source_component_id, period_year, period_month)
            WHERE source_component_id IS NOT NULL
              AND period_year IS NOT NULL
              AND period_month IS NOT NULL
        """.trimIndent())

        // Append-only history of every successful salary calculation.
        exec("""
            CREATE TABLE IF NOT EXISTS payroll_calculation_history (
                id UUID PRIMARY KEY,
                salary_record_id UUID NOT NULL,
                employee_id UUID NOT NULL,
                employee_name VARCHAR(150) NOT NULL,
                calculated_by_id UUID,
                calculated_by_name VARCHAR(150) NOT NULL,
                period_year INTEGER NOT NULL,
                period_month INTEGER NOT NULL,
                total_amount DOUBLE PRECISION NOT NULL,
                created_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_created_idx ON payroll_calculation_history(created_at DESC)")
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_record_idx ON payroll_calculation_history(salary_record_id)")

        // Backfill legacy records exactly once, so deleting a history entry stays permanent.
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("""
            WITH backfill_marker AS (
                INSERT INTO application_migrations (key, applied_at)
                VALUES (
                    '2026-12-payroll-calculation-history-backfill',
                    (EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT
                )
                ON CONFLICT (key) DO NOTHING
                RETURNING key
            )
            INSERT INTO payroll_calculation_history (
                id, salary_record_id, employee_id, employee_name,
                calculated_by_id, calculated_by_name,
                period_year, period_month, total_amount, created_at
            )
            SELECT
                gen_random_uuid(), sr.id, sr.user_id, u.name,
                NULL, 'Неизвестно (старый расчёт)',
                sr.period_year, sr.period_month, sr.total_amount, sr.calculated_at
            FROM salary_records sr
            INNER JOIN users u ON u.id = sr.user_id
            CROSS JOIN backfill_marker
        """.trimIndent())

        // 🔥 Инициализируем дефолтные роли
        initDefaultRoles()
        ensureCompanyUser()

    }

    ensurePermissionCompatibilityMigration()
    ensureNotificationBroadcastPermissionMigration()
    ensurePersonalTimesheetDefaultIsUserScoped()
    ensureChatPermissionForExistingRoles()

    // 🆕 Инициализация Telegram Bot после подключения к БД:
    // polling и привязка по коду используют таблицы notification_preferences/telegram_links.
    TelegramService.init(
        token = System.getenv("TELEGRAM_BOT_TOKEN"),
        chatId = System.getenv("TELEGRAM_CHAT_ID")
    )

    // 📒 Запуск сервиса автоматического начисления суточных
    PerDiemService.startScheduler()

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }

    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 45.seconds
        maxFrameSize = 64 * 1024
        masking = false
    }

    install(CORS) {
        allowHost("138.16.177.245", schemes = listOf("http"))

        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        allowHeader("X-Session-Token")

        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
    }


    routing {
        // Legacy receipt URLs remain available only after authentication and
        // ownership/scope checks. Other uploaded files use their dedicated protected APIs.
        get("/uploads/{filePath...}") {
            val session = SessionManager.validate(call.request.headers["X-Session-Token"])
                ?: return@get call.respond(HttpStatusCode.Unauthorized, "Session expired")

            val relativePath = call.parameters.getAll("filePath")?.joinToString("/")
                ?.takeIf { it.isNotBlank() }
                ?: return@get call.respond(HttpStatusCode.NotFound)

            val storageUrl = "/uploads/$relativePath"
            val receiptAndExpense = transaction {
                val receipt = ExpenseReceiptsTable.selectAll()
                    .where { ExpenseReceiptsTable.imageUrl eq storageUrl }
                    .singleOrNull() ?: return@transaction null
                val expense = ExpensesTable.selectAll()
                    .where { ExpensesTable.id eq receipt[ExpenseReceiptsTable.expenseId].value }
                    .singleOrNull() ?: return@transaction null
                receipt to expense
            } ?: return@get call.respond(HttpStatusCode.NotFound)

            val expense = receiptAndExpense.second
            if (expense[ExpensesTable.deletedAt] != null) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            if (
                expense[ExpensesTable.expenseScope] == "DIRECTOR" &&
                !PermissionMiddleware.canView(session.userId, Permission.DIRECTOR_EXPENSES)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }
            if (
                expense[ExpensesTable.userId].value != session.userId &&
                !PermissionMiddleware.canView(session.userId, Permission.EXPENSES_ALL)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }

            val uploadsRoot = File("uploads").canonicalFile
            val file = File(uploadsRoot, relativePath).canonicalFile
            if (!file.toPath().startsWith(uploadsRoot.toPath()) || !file.isFile) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondFile(file)
        }

        get("/health") {
            call.respondText("{ \"status\": \"ok\", \"timestamp\": ${System.currentTimeMillis()} }")
        }
        authRoutes()
        dataRoutes()
        chatRoutes()
        platformRoutes()

        // 🆕 Раздача статики веб-клиента
        staticFiles("/", File("web-client/dist")) {
            default("index.html") // 🔥 Ключевой момент для SPA!
        }
    }
}

// ✅ Функция верхнего уровня (НЕ внутри module!)
private fun initDefaultRoles() {
    transaction {
        // 🎯 ТОЧНАЯ МАТРИЦА ПРАВ: permission -> V/C/E/D
        // V=canView, C=canCreate, E=canEdit, D=canDelete
        data class Actions(val v: Boolean, val c: Boolean, val e: Boolean, val d: Boolean)

        val rolesConfig = mapOf(
            "superadmin" to mapOf(
                "displayName" to "Супер-админ",
                "description" to "Полный доступ ко всему",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, true, true),
                    "payroll" to Actions(true, true, true, true),
                    "expenses_all" to Actions(true, true, true, true),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(true, true, true, true),
                    "vacations_all" to Actions(true, true, true, true),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, true, true),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, true, true, true),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, true, true, true),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "admin" to mapOf(
                "displayName" to "Администратор",
                "description" to "Управление проектами, сотрудниками и финансами",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, true, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, true, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, true, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "director" to mapOf(
                "displayName" to "Директор",
                "description" to "Просмотр аналитики и отчётов",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(true, false, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, false, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, false, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, false, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, false, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, false, false, false),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "tech" to mapOf(
                "displayName" to "Тех. отдел",
                "description" to "Доступ к табелям и техническим разделам",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "logist" to mapOf(
                "displayName" to "Логист",
                "description" to "Управление командировками",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "office" to mapOf(
                "displayName" to "Офис",
                "description" to "Доступ к проектной документации и офисным разделам",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "employee" to mapOf(
                "displayName" to "Сотрудник",
                "description" to "Только свои данные",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            )
        )
        val allPermissionKeys = Permission.entries.map { it.key }.toSet()

        // Создаём или обновляем роли
        rolesConfig.forEach { (roleName, config) ->
            @Suppress("UNCHECKED_CAST")
            val displayName = config["displayName"] as String
            @Suppress("UNCHECKED_CAST")
            val description = config["description"] as String
            @Suppress("UNCHECKED_CAST")
            val permissions = config["permissions"] as Map<String, Actions>
            // Начальные значения для всех permission. Существующие настройки администратора сохраняются.
            val completePermissions = allPermissionKeys.associateWith { permission ->
                permissions[permission] ?: Actions(false, false, false, false)
            }

            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()?.get(RolesTable.id)?.value
                ?: run {
                    val id = UUID.randomUUID()
                    RolesTable.insert {
                        it[RolesTable.id] = id
                        it[RolesTable.name] = roleName
                        it[RolesTable.displayName] = displayName
                        it[RolesTable.description] = description
                    }
                    id
                }

            // 🔄 Обновляем ВСЕ права (не только новые) — миграция
            completePermissions.forEach { (perm, actions) ->
                val existing = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                                (RolePermissionsTable.permission eq perm)
                    }.singleOrNull()

                if (existing == null) {
                    // Existing RBAC settings are administrator-owned. Seed only missing rows.
                    RolePermissionsTable.insert {
                        it[RolePermissionsTable.id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = perm
                        it[canView] = actions.v
                        it[canCreate] = actions.c
                        it[canEdit] = actions.e
                        it[canDelete] = actions.d
                    }
                }
            }
        }

        // Удаляем лишние permissions, которых нет в конфиге
        val validPermissions = allPermissionKeys

        // Находим все уникальные права в БД и удаляем те, которых нет в валидном списке
        val dbPermissions = RolePermissionsTable.selectAll()
            .map { it[RolePermissionsTable.permission] }
            .distinct()
        val permissionsToDelete = dbPermissions.filter { it !in validPermissions }

        // Удаляем устаревшие permissions по одной
        permissionsToDelete.forEach { perm ->
            RolePermissionsTable.deleteWhere {
                RolePermissionsTable.permission eq perm
            }
        }
    }

    // Сбрасываем весь кеш прав после обновления
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
    println("✅ Дефолтные роли инициализированы/обновлены с точной матрицей прав")
}
private fun ensureCompanyUser() {
    transaction {
        val exists = UsersTable.selectAll().where { UsersTable.login eq "proles_company" }.singleOrNull()
        if (exists == null) {
            UsersTable.insert {
                it[id] = UUID.randomUUID()
                it[email] = "proles.company@proles.local"
                it[login] = "proles_company"
                it[lastName] = "Proles"
                it[firstName] = "Company"
                it[name] = "Proles Company"
                it[passwordHash] = BCrypt.withDefaults().hashToString(12, UUID.randomUUID().toString().toCharArray())
                it[role] = "employee"
                it[position] = "Системный пользователь"
            }
            println("✅ Создан системный пользователь расходов: Proles Company")
        } else if (exists[UsersTable.name] != "Proles Company") {
            UsersTable.update({ UsersTable.login eq "proles_company" }) { it[name] = "Proles Company"; it[lastName] = "Proles"; it[firstName] = "Company" }
        }
    }
}

private object ApplicationMigrationsTable : Table("application_migrations") {
    val key = varchar("key", 150)
    val appliedAt = long("applied_at")
    override val primaryKey = PrimaryKey(key)
}

/**
 * One-time compatibility migration for permission keys introduced when access
 * checks were moved from role shortcuts to explicit RBAC permissions.
 */
private fun ensurePermissionCompatibilityMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-rbac-income-and-personal-timesheet"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        // Preserve the old "all incomes" visibility and finance-management actions
        // for custom roles that do not yet have the dedicated INCOMES permission.
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val hasIncomePermission = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!hasIncomePermission) {
                val legacyView = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                if (legacyView != null || legacyManage != null) {
                    RolePermissionsTable.insert {
                        it[id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = Permission.INCOMES.key
                        it[RolePermissionsTable.canView] = legacyView?.get(RolePermissionsTable.canView) ?: false
                        it[RolePermissionsTable.canCreate] = legacyManage?.get(RolePermissionsTable.canCreate) ?: false
                        it[RolePermissionsTable.canEdit] = legacyManage?.get(RolePermissionsTable.canEdit) ?: false
                        it[RolePermissionsTable.canDelete] = legacyManage?.get(RolePermissionsTable.canDelete) ?: false
                    }
                }
            }
        }

        // Preserve access for the existing administrative notification senders.
        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        // Preserve user-level income overrides where the old expense permissions
        // were used to control finance access.
        UsersTable.selectAll().forEach { userRow ->
            val userId = userRow[UsersTable.id].value
            val existingIncomeOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq userId) and
                        (UserPermissionOverridesTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!existingIncomeOverride) {
                val legacyView = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                val canView = legacyView?.get(UserPermissionOverridesTable.canView)
                val canCreate = legacyManage?.get(UserPermissionOverridesTable.canCreate)
                val canEdit = legacyManage?.get(UserPermissionOverridesTable.canEdit)
                val canDelete = legacyManage?.get(UserPermissionOverridesTable.canDelete)
                if (canView != null || canCreate != null || canEdit != null || canDelete != null) {
                    UserPermissionOverridesTable.insert {
                        it[id] = UUID.randomUUID()
                        it[UserPermissionOverridesTable.userId] = userId
                        it[UserPermissionOverridesTable.permission] = Permission.INCOMES.key
                        it[UserPermissionOverridesTable.canView] = canView
                        it[UserPermissionOverridesTable.canCreate] = canCreate
                        it[UserPermissionOverridesTable.canEdit] = canEdit
                        it[UserPermissionOverridesTable.canDelete] = canDelete
                    }
                }
            }
        }

        // Before RBAC existed, the personal timesheet was exposed by a login-only
        // exception. Migrate that exception once to a normal user permission.
        val legacyPersonalTimesheetUserId = UsersTable.selectAll()
            .where { UsersTable.login eq "a.ermashkevich" }
            .singleOrNull()
            ?.get(UsersTable.id)
            ?.value
        if (legacyPersonalTimesheetUserId != null) {
            val existingPersonalOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq legacyPersonalTimesheetUserId) and
                        (UserPermissionOverridesTable.permission eq Permission.PERSONAL_TIMESHEET.key)
                }
                .limit(1)
                .any()
            if (!existingPersonalOverride) {
                UserPermissionOverridesTable.insert {
                    it[id] = UUID.randomUUID()
                    it[UserPermissionOverridesTable.userId] = legacyPersonalTimesheetUserId
                    it[UserPermissionOverridesTable.permission] = Permission.PERSONAL_TIMESHEET.key
                    it[UserPermissionOverridesTable.canView] = true
                    it[UserPermissionOverridesTable.canCreate] = true
                    it[UserPermissionOverridesTable.canEdit] = true
                    it[UserPermissionOverridesTable.canDelete] = true
                }
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
}

/**
 * Existing built-in roles already have a NOTIFICATIONS row with create=false.
 * The generic event/broadcast endpoint is now protected by NOTIFICATIONS.create,
 * so grant that capability to the legacy administrative roles exactly once.
 */
private fun ensureNotificationBroadcastPermissionMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-notification-broadcast-permission"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

/**
 * Personal-timesheet access is user-specific, not a role-wide capability.
 * The legacy account receives a user override in the preceding compatibility migration.
 */
private fun ensurePersonalTimesheetDefaultIsUserScoped() {
    transaction {
        val migrationKey = "2026-12-personal-timesheet-user-scope"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        val superAdminRoleId = RolesTable.selectAll()
            .where { RolesTable.name eq "superadmin" }
            .singleOrNull()
            ?.get(RolesTable.id)
            ?.value
        if (superAdminRoleId != null) {
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq superAdminRoleId) and
                    (RolePermissionsTable.permission eq Permission.PERSONAL_TIMESHEET.key)
            }) {
                it[RolePermissionsTable.canView] = false
                it[RolePermissionsTable.canCreate] = false
                it[RolePermissionsTable.canEdit] = false
                it[RolePermissionsTable.canDelete] = false
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

private fun ensureChatPermissionForExistingRoles() {
    transaction {
        val chatPermission = Permission.CHAT.key
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val exists = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq chatPermission)
                }
                .limit(1)
                .any()
            if (!exists) {
                RolePermissionsTable.insert {
                    it[id] = UUID.randomUUID()
                    it[RolePermissionsTable.roleId] = roleId
                    it[RolePermissionsTable.permission] = chatPermission
                    it[RolePermissionsTable.canView] = true
                    it[RolePermissionsTable.canCreate] = true
                    it[RolePermissionsTable.canEdit] = true
                    it[RolePermissionsTable.canDelete] = true
                }
            }
        }
    }
}
}DECLARE
                current_balance NUMERIC(14, 2);
                delta NUMERIC(14, 2);
            BEGIN
                PERFORM 1
                  FROM users
                 WHERE id = NEW.user_id
                 FOR UPDATE;

                SELECT balance
                  INTO current_balance
                  FROM employee_balances
                 WHERE user_id = NEW.user_id;

                delta := CASE NEW.transaction_type
                    WHEN 'WITHHOLDING' THEN NEW.amount
                    WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                    WHEN 'REPAYMENT' THEN -ABS(NEW.amount)
                    WHEN 'ADJUSTMENT_DECREASE' THEN -ABS(NEW.amount)
                    WHEN 'REVERSAL' THEN 0
                    ELSE 0
                END;

                IF NEW.transaction_type = 'REVERSAL' THEN
                    SELECT CASE original.transaction_type
                        WHEN 'WITHHOLDING' THEN NEW.amount
                        WHEN 'ADJUSTMENT_INCREASE' THEN NEW.amount
                        WHEN 'REPAYMENT' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        WHEN 'ADJUSTMENT_DECREASE' THEN
                            CASE
                                WHEN original.amount < 0 AND NEW.amount > 0 THEN NEW.amount
                                ELSE -NEW.amount
                            END
                        ELSE 0
                    END
                    INTO delta
                    FROM employee_balance_transactions original
                    WHERE original.id = NEW.reversed_transaction_id
                      AND original.user_id = NEW.user_id;

                    IF delta IS NULL THEN
                        RAISE EXCEPTION
                            'Сторнируемая операция не найдена или относится к другому сотруднику'
                            USING ERRCODE = '23514';
                    END IF;
                END IF;

                IF COALESCE(current_balance, 0) + delta < 0 THEN
                    RAISE EXCEPTION
                        'Операция превышает доступный баланс удержаний'
                        USING ERRCODE = '23514';
                END IF;

                RETURN NEW;
            END;$$
        """.trimIndent())

        // Для неоплаченных старых расчётов сторнируем предварительные операции.
        // Сумма сторно отрицательная независимо от исходного знака старого REPAYMENT.
        val unpaidSalaryIds = SalaryRecordsTable.selectAll()
            .toList()
            .filter { it[SalaryRecordsTable.status].lowercase() != "paid" }
            .map { it[SalaryRecordsTable.id].value }
            .toSet()
        val balanceRows = EmployeeBalanceTransactionsTable.selectAll().toList()
        val alreadyReversedIds = balanceRows
            .mapNotNull { it[EmployeeBalanceTransactionsTable.reversedTransactionId] }
            .toSet()
        balanceRows
            .filter { row ->
                val salaryRecordId = row[EmployeeBalanceTransactionsTable.salaryRecordId]?.value
                val idempotencyKey = row[EmployeeBalanceTransactionsTable.idempotencyKey].orEmpty()
                val isOldPreviewOperation = salaryRecordId != null &&
                    idempotencyKey.startsWith("salary:$salaryRecordId:") &&
                    (idempotencyKey.endsWith(":withholding") || idempotencyKey.endsWith(":repayment"))
                salaryRecordId != null &&
                    salaryRecordId in unpaidSalaryIds &&
                    isOldPreviewOperation &&
                    row[EmployeeBalanceTransactionsTable.transactionType] in setOf("WITHHOLDING", "REPAYMENT") &&
                    row[EmployeeBalanceTransactionsTable.reversedTransactionId] == null &&
                    row[EmployeeBalanceTransactionsTable.id].value !in alreadyReversedIds
            }
            .forEachIndexed { index, original ->
                val originalId = original[EmployeeBalanceTransactionsTable.id].value
                val key = "salary:unpaid-migration:$originalId"
                val alreadyMigrated = EmployeeBalanceTransactionsTable.selectAll()
                    .where { EmployeeBalanceTransactionsTable.idempotencyKey eq key }
                    .limit(1)
                    .any()
                if (!alreadyMigrated) {
                    EmployeeBalanceTransactionsTable.insert {
                        it[EmployeeBalanceTransactionsTable.id] = UUID.randomUUID()
                        it[EmployeeBalanceTransactionsTable.userId] =
                            original[EmployeeBalanceTransactionsTable.userId].value
                        it[EmployeeBalanceTransactionsTable.salaryRecordId] =
                            original[EmployeeBalanceTransactionsTable.salaryRecordId]
                        it[EmployeeBalanceTransactionsTable.transactionType] = "REVERSAL"
                        it[EmployeeBalanceTransactionsTable.amount] =
                            original[EmployeeBalanceTransactionsTable.amount].abs().negate()
                        it[EmployeeBalanceTransactionsTable.comment] =
                            "Отмена неподтверждённой операции предварительного расчёта"
                        it[EmployeeBalanceTransactionsTable.createdBy] =
                            original[EmployeeBalanceTransactionsTable.createdBy].value
                        it[EmployeeBalanceTransactionsTable.createdAt] =
                            System.currentTimeMillis() + index
                        it[EmployeeBalanceTransactionsTable.reversedTransactionId] = originalId
                        it[EmployeeBalanceTransactionsTable.idempotencyKey] = key
                    }
                }
            }

//        SchemaUtils.createMissingTablesAndColumns(
//            UsersTable, PositionsTable, ProjectsTable, PersonalTimesheetTasksTable,
//            PersonalTimesheetCategoriesTable, TimeEntriesTable, ExpensesTable,
//            IncomesTable,
//            VacationsTable, DayOffsTable, BusinessTripsTable,
//            NotificationsTable, ExpenseReceiptsTable, FcmTokensTable,
//            NotificationPreferencesTable, TelegramLinksTable,
//            RolesTable, RolePermissionsTable, UserPermissionOverridesTable,
//            TicketsTable, TicketRecipientsTable,
//            SalaryComponentsTable,
//            SalaryRecordsTable,
//            SessionsTable,
//            SubprojectsTable,
//            TnpaDocumentsTable,
//            EmployeeBalanceTransactionsTable,
//            ChatConversationsTable,
//            ChatConversationMembersTable,
//            ChatMessagesTable,
//            ChatAttachmentsTable,
//            TicketReceiptsTable
//        )

        exec("CREATE UNIQUE INDEX IF NOT EXISTS chat_member_conversation_user_uidx ON chat_conversation_members(conversation_id, user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_member_user_idx ON chat_conversation_members(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_conversation_created_idx ON chat_messages(conversation_id, created_at DESC)")
        exec("""
            CREATE TABLE IF NOT EXISTS chat_message_deliveries (
                id UUID PRIMARY KEY,
                message_id UUID NOT NULL REFERENCES chat_messages(id) ON DELETE CASCADE,
                user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                delivered_at BIGINT,
                read_at BIGINT,
                UNIQUE(message_id, user_id)
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_user_idx ON chat_message_deliveries(user_id)")
        exec("CREATE INDEX IF NOT EXISTS chat_message_delivery_message_idx ON chat_message_deliveries(message_id)")

        // 💼 Затраты на реализацию проекта: отдельные записи, чтобы несколько добавлений суммировались.
        exec("""
            CREATE TABLE IF NOT EXISTS project_realization_costs (
                id UUID PRIMARY KEY,
                project_id UUID NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                amount DOUBLE PRECISION NOT NULL DEFAULT 0,
                comment TEXT NOT NULL DEFAULT '',
                date DATE NOT NULL,
                created_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_project_idx ON project_realization_costs(project_id)")
        exec("CREATE INDEX IF NOT EXISTS project_realization_costs_date_idx ON project_realization_costs(date)")

        // 🔐 Идемпотентно приводим таблицу настроек уведомлений к актуальной схеме.
        // Это защищает существующие БД, созданные до появления новых настроек.
        exec("""
            CREATE TABLE IF NOT EXISTS notification_preferences (
                id UUID PRIMARY KEY,
                user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
                trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                telegram_link_code VARCHAR(20) UNIQUE,
                telegram_linked_at BIGINT,
                telegram_chat_id VARCHAR(100) UNIQUE,
                telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                email VARCHAR(255) NOT NULL DEFAULT ''
            )
        """.trimIndent())
        exec("""
            ALTER TABLE notification_preferences
                ADD COLUMN IF NOT EXISTS trip_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS dayoff_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS expense_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS income_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS payroll_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_visible_to_all BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS trip_change_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS vacation_decision_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS ticket_receipt_enabled BOOLEAN NOT NULL DEFAULT TRUE,
             ADD COLUMN IF NOT EXISTS chat_message_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS privacy_defaults_configured BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS telegram_link_code VARCHAR(20),
                ADD COLUMN IF NOT EXISTS telegram_linked_at BIGINT,
                ADD COLUMN IF NOT EXISTS telegram_chat_id VARCHAR(100),
                ADD COLUMN IF NOT EXISTS telegram_linked_username VARCHAR(100) NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS email_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS email VARCHAR(255) NOT NULL DEFAULT ''
        """.trimIndent())
        exec("ALTER TABLE notification_preferences DROP COLUMN IF EXISTS trip_telegram_broadcast, DROP COLUMN IF EXISTS expense_created_enabled")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_user_id ON notification_preferences(user_id)")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_link_code ON notification_preferences(telegram_link_code) WHERE telegram_link_code IS NOT NULL")
        exec("CREATE UNIQUE INDEX IF NOT EXISTS uq_notification_preferences_chat_id ON notification_preferences(telegram_chat_id) WHERE telegram_chat_id IS NOT NULL")

        // Множественные чеки, приложенные к одному билету.
        // Существующие записи с одиночным receipt_path остаются совместимыми.
        exec("""
            CREATE TABLE IF NOT EXISTS ticket_receipts (
                id UUID PRIMARY KEY,
                ticket_id UUID NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
                image_url TEXT NOT NULL,
                uploaded_at BIGINT NOT NULL DEFAULT 0
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS ticket_receipts_ticket_idx ON ticket_receipts(ticket_id)")

        // Служебный флаг автоматических расходов (в том числе суточных).
        // expense_scope остаётся GENERAL/DIRECTOR и продолжает управлять видимостью.
        exec("""
            ALTER TABLE expenses
                ADD COLUMN IF NOT EXISTS is_auto_generated BOOLEAN NOT NULL DEFAULT FALSE
        """.trimIndent())

        // Поля, появившиеся после первоначального создания таблицы командировок.
        exec("""
            ALTER TABLE business_trips
                ADD COLUMN IF NOT EXISTS purpose TEXT NOT NULL DEFAULT ''
        """.trimIndent())

        // 🔥 Миграция старых вариантов типа суточных в единый PER_DIEM.
        // Обновляем только значение типа — сами расходы, суммы и связи не затрагиваются.
        exec("UPDATE expenses SET type = 'PER_DIEM' WHERE LOWER(type) IN ('per_diem', 'perdiem')")

        // Помесячная история компонентов зарплаты. NULL-период сохраняет legacy-компоненты
        // с непрерывным действием от effective_from для обратной совместимости.
        exec("""
            ALTER TABLE salary_components
                ADD COLUMN IF NOT EXISTS period_year INTEGER,
                ADD COLUMN IF NOT EXISTS period_month INTEGER,
                ADD COLUMN IF NOT EXISTS source_component_id UUID,
                ADD COLUMN IF NOT EXISTS renew BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS comment_filter TEXT NOT NULL DEFAULT '',
                ADD COLUMN IF NOT EXISTS piece_unit VARCHAR(16) NOT NULL DEFAULT 'ENTRY'
        """.trimIndent())
        exec("""
            CREATE UNIQUE INDEX IF NOT EXISTS salary_components_source_period_uidx
            ON salary_components(source_component_id, period_year, period_month)
            WHERE source_component_id IS NOT NULL
              AND period_year IS NOT NULL
              AND period_month IS NOT NULL
        """.trimIndent())

        // Append-only history of every successful salary calculation.
        exec("""
            CREATE TABLE IF NOT EXISTS payroll_calculation_history (
                id UUID PRIMARY KEY,
                salary_record_id UUID NOT NULL,
                employee_id UUID NOT NULL,
                employee_name VARCHAR(150) NOT NULL,
                calculated_by_id UUID,
                calculated_by_name VARCHAR(150) NOT NULL,
                period_year INTEGER NOT NULL,
                period_month INTEGER NOT NULL,
                total_amount DOUBLE PRECISION NOT NULL,
                created_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_created_idx ON payroll_calculation_history(created_at DESC)")
        exec("CREATE INDEX IF NOT EXISTS payroll_calculation_history_record_idx ON payroll_calculation_history(salary_record_id)")

        // Backfill legacy records exactly once, so deleting a history entry stays permanent.
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())
        exec("""
            WITH backfill_marker AS (
                INSERT INTO application_migrations (key, applied_at)
                VALUES (
                    '2026-12-payroll-calculation-history-backfill',
                    (EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT
                )
                ON CONFLICT (key) DO NOTHING
                RETURNING key
            )
            INSERT INTO payroll_calculation_history (
                id, salary_record_id, employee_id, employee_name,
                calculated_by_id, calculated_by_name,
                period_year, period_month, total_amount, created_at
            )
            SELECT
                gen_random_uuid(), sr.id, sr.user_id, u.name,
                NULL, 'Неизвестно (старый расчёт)',
                sr.period_year, sr.period_month, sr.total_amount, sr.calculated_at
            FROM salary_records sr
            INNER JOIN users u ON u.id = sr.user_id
            CROSS JOIN backfill_marker
        """.trimIndent())

        // 🔥 Инициализируем дефолтные роли
        initDefaultRoles()
        ensureCompanyUser()

    }

    ensurePermissionCompatibilityMigration()
    ensureNotificationBroadcastPermissionMigration()
    ensurePersonalTimesheetDefaultIsUserScoped()
    ensureChatPermissionForExistingRoles()

    // 🆕 Инициализация Telegram Bot после подключения к БД:
    // polling и привязка по коду используют таблицы notification_preferences/telegram_links.
    TelegramService.init(
        token = System.getenv("TELEGRAM_BOT_TOKEN"),
        chatId = System.getenv("TELEGRAM_CHAT_ID")
    )

    // 📒 Запуск сервиса автоматического начисления суточных
    PerDiemService.startScheduler()

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }

    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 45.seconds
        maxFrameSize = 64 * 1024
        masking = false
    }

    install(CORS) {
        allowHost("138.16.177.245", schemes = listOf("http"))

        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        allowHeader("X-Session-Token")

        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
    }


    routing {
        // Legacy receipt URLs remain available only after authentication and
        // ownership/scope checks. Other uploaded files use their dedicated protected APIs.
        get("/uploads/{filePath...}") {
            val session = SessionManager.validate(call.request.headers["X-Session-Token"])
                ?: return@get call.respond(HttpStatusCode.Unauthorized, "Session expired")

            val relativePath = call.parameters.getAll("filePath")?.joinToString("/")
                ?.takeIf { it.isNotBlank() }
                ?: return@get call.respond(HttpStatusCode.NotFound)

            val storageUrl = "/uploads/$relativePath"
            val receiptAndExpense = transaction {
                val receipt = ExpenseReceiptsTable.selectAll()
                    .where { ExpenseReceiptsTable.imageUrl eq storageUrl }
                    .singleOrNull() ?: return@transaction null
                val expense = ExpensesTable.selectAll()
                    .where { ExpensesTable.id eq receipt[ExpenseReceiptsTable.expenseId].value }
                    .singleOrNull() ?: return@transaction null
                receipt to expense
            } ?: return@get call.respond(HttpStatusCode.NotFound)

            val expense = receiptAndExpense.second
            if (expense[ExpensesTable.deletedAt] != null) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            if (
                expense[ExpensesTable.expenseScope] == "DIRECTOR" &&
                !PermissionMiddleware.canView(session.userId, Permission.DIRECTOR_EXPENSES)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }
            if (
                expense[ExpensesTable.userId].value != session.userId &&
                !PermissionMiddleware.canView(session.userId, Permission.EXPENSES_ALL)
            ) {
                return@get call.respond(HttpStatusCode.Forbidden, "Access denied")
            }

            val uploadsRoot = File("uploads").canonicalFile
            val file = File(uploadsRoot, relativePath).canonicalFile
            if (!file.toPath().startsWith(uploadsRoot.toPath()) || !file.isFile) {
                return@get call.respond(HttpStatusCode.NotFound)
            }
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respondFile(file)
        }

        get("/health") {
            call.respondText("{ \"status\": \"ok\", \"timestamp\": ${System.currentTimeMillis()} }")
        }
        authRoutes()
        dataRoutes()
        chatRoutes()
        platformRoutes()

        // 🆕 Раздача статики веб-клиента
        staticFiles("/", File("web-client/dist")) {
            default("index.html") // 🔥 Ключевой момент для SPA!
        }
    }
}

// ✅ Функция верхнего уровня (НЕ внутри module!)
private fun initDefaultRoles() {
    transaction {
        // 🎯 ТОЧНАЯ МАТРИЦА ПРАВ: permission -> V/C/E/D
        // V=canView, C=canCreate, E=canEdit, D=canDelete
        data class Actions(val v: Boolean, val c: Boolean, val e: Boolean, val d: Boolean)

        val rolesConfig = mapOf(
            "superadmin" to mapOf(
                "displayName" to "Супер-админ",
                "description" to "Полный доступ ко всему",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, true, true),
                    "payroll" to Actions(true, true, true, true),
                    "expenses_all" to Actions(true, true, true, true),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(true, true, true, true),
                    "vacations_all" to Actions(true, true, true, true),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, true, true),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, true, true, true),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, true, true, true),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "admin" to mapOf(
                "displayName" to "Администратор",
                "description" to "Управление проектами, сотрудниками и финансами",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, true, true, true),
                    "tnpa" to Actions(true, true, true, true),
                    "employees" to Actions(true, true, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, true, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, true, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, true, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, true, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, true, true, true),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, true, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "director" to mapOf(
                "displayName" to "Директор",
                "description" to "Просмотр аналитики и отчётов",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(true, true, true, true),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(true, false, false, false),
                    "payroll" to Actions(true, true, true, false),
                    "expenses_all" to Actions(true, false, false, false),
                    "incomes" to Actions(true, true, true, true),
                    "expenses_manage_all" to Actions(true, true, true, true),
                    "director_expenses" to Actions(true, true, true, true),
                    "business_trips_all" to Actions(true, false, false, false),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(true, false, false, false),
                    "vacations_manage_all" to Actions(true, true, true, true),
                    "dayoffs_all" to Actions(true, false, false, false),
                    "notifications" to Actions(true, true, false, false),
                    "notifications_all_view" to Actions(true, false, false, false),
                    "analytics" to Actions(true, false, false, false),
                    "cost_calculation" to Actions(true, false, false, false),
                    "tickets" to Actions(true, false, false, false),
                    "tickets_all_view" to Actions(true, false, false, false),
                    "tickets_manage_all" to Actions(true, true, true, true),
                    "permissions" to Actions(true, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "tech" to mapOf(
                "displayName" to "Тех. отдел",
                "description" to "Доступ к табелям и техническим разделам",
                "permissions" to mapOf(
                    "timesheet" to Actions(true, true, true, true),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "logist" to mapOf(
                "displayName" to "Логист",
                "description" to "Управление командировками",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "business_trips_all" to Actions(true, true, true, true),
                    "business_trips_manage_all" to Actions(true, true, true, true),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "office" to mapOf(
                "displayName" to "Офис",
                "description" to "Доступ к проектной документации и офисным разделам",
                "permissions" to mapOf(
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            ),
            "employee" to mapOf(
                "displayName" to "Сотрудник",
                "description" to "Только свои данные",
                "permissions" to mapOf(
                    "timesheet" to Actions(false, false, false, false),
                    "timesheet_all" to Actions(false, false, false, false),
                    "projects" to Actions(true, false, false, false),
                    "tnpa" to Actions(true, false, false, false),
                    "employees" to Actions(false, false, false, false),
                    "payroll" to Actions(false, false, false, false),
                    "expenses_all" to Actions(false, false, false, false),
                    "expenses_manage_all" to Actions(false, false, false, false),
                    "director_expenses" to Actions(false, false, false, false),
                    "business_trips_all" to Actions(false, false, false, false),
                    "business_trips_manage_all" to Actions(false, false, false, false),
                    "business_trips_retroactive" to Actions(false, false, false, false),
                    "vacations_all" to Actions(false, false, false, false),
                    "vacations_manage_all" to Actions(false, false, false, false),
                    "dayoffs_all" to Actions(false, false, false, false),
                    "notifications" to Actions(true, false, false, false),
                    "notifications_all_view" to Actions(false, false, false, false),
                    "analytics" to Actions(false, false, false, false),
                    "cost_calculation" to Actions(false, false, false, false),
                    "tickets" to Actions(true, true, false, false),
                    "tickets_all_view" to Actions(false, false, false, false),
                    "tickets_manage_all" to Actions(false, false, false, false),
                    "permissions" to Actions(false, false, false, false),
                    "chat" to Actions(true, true, true, true),
                )
            )
        )
        val allPermissionKeys = Permission.entries.map { it.key }.toSet()

        // Создаём или обновляем роли
        rolesConfig.forEach { (roleName, config) ->
            @Suppress("UNCHECKED_CAST")
            val displayName = config["displayName"] as String
            @Suppress("UNCHECKED_CAST")
            val description = config["description"] as String
            @Suppress("UNCHECKED_CAST")
            val permissions = config["permissions"] as Map<String, Actions>
            // Начальные значения для всех permission. Существующие настройки администратора сохраняются.
            val completePermissions = allPermissionKeys.associateWith { permission ->
                permissions[permission] ?: Actions(false, false, false, false)
            }

            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()?.get(RolesTable.id)?.value
                ?: run {
                    val id = UUID.randomUUID()
                    RolesTable.insert {
                        it[RolesTable.id] = id
                        it[RolesTable.name] = roleName
                        it[RolesTable.displayName] = displayName
                        it[RolesTable.description] = description
                    }
                    id
                }

            // 🔄 Обновляем ВСЕ права (не только новые) — миграция
            completePermissions.forEach { (perm, actions) ->
                val existing = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                                (RolePermissionsTable.permission eq perm)
                    }.singleOrNull()

                if (existing == null) {
                    // Existing RBAC settings are administrator-owned. Seed only missing rows.
                    RolePermissionsTable.insert {
                        it[RolePermissionsTable.id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = perm
                        it[canView] = actions.v
                        it[canCreate] = actions.c
                        it[canEdit] = actions.e
                        it[canDelete] = actions.d
                    }
                }
            }
        }

        // Удаляем лишние permissions, которых нет в конфиге
        val validPermissions = allPermissionKeys

        // Находим все уникальные права в БД и удаляем те, которых нет в валидном списке
        val dbPermissions = RolePermissionsTable.selectAll()
            .map { it[RolePermissionsTable.permission] }
            .distinct()
        val permissionsToDelete = dbPermissions.filter { it !in validPermissions }

        // Удаляем устаревшие permissions по одной
        permissionsToDelete.forEach { perm ->
            RolePermissionsTable.deleteWhere {
                RolePermissionsTable.permission eq perm
            }
        }
    }

    // Сбрасываем весь кеш прав после обновления
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
    println("✅ Дефолтные роли инициализированы/обновлены с точной матрицей прав")
}
private fun ensureCompanyUser() {
    transaction {
        val exists = UsersTable.selectAll().where { UsersTable.login eq "proles_company" }.singleOrNull()
        if (exists == null) {
            UsersTable.insert {
                it[id] = UUID.randomUUID()
                it[email] = "proles.company@proles.local"
                it[login] = "proles_company"
                it[lastName] = "Proles"
                it[firstName] = "Company"
                it[name] = "Proles Company"
                it[passwordHash] = BCrypt.withDefaults().hashToString(12, UUID.randomUUID().toString().toCharArray())
                it[role] = "employee"
                it[position] = "Системный пользователь"
            }
            println("✅ Создан системный пользователь расходов: Proles Company")
        } else if (exists[UsersTable.name] != "Proles Company") {
            UsersTable.update({ UsersTable.login eq "proles_company" }) { it[name] = "Proles Company"; it[lastName] = "Proles"; it[firstName] = "Company" }
        }
    }
}

private object ApplicationMigrationsTable : Table("application_migrations") {
    val key = varchar("key", 150)
    val appliedAt = long("applied_at")
    override val primaryKey = PrimaryKey(key)
}

/**
 * One-time compatibility migration for permission keys introduced when access
 * checks were moved from role shortcuts to explicit RBAC permissions.
 */
private fun ensurePermissionCompatibilityMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-rbac-income-and-personal-timesheet"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        // Preserve the old "all incomes" visibility and finance-management actions
        // for custom roles that do not yet have the dedicated INCOMES permission.
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val hasIncomePermission = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!hasIncomePermission) {
                val legacyView = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = RolePermissionsTable.selectAll()
                    .where {
                        (RolePermissionsTable.roleId eq roleId) and
                            (RolePermissionsTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                if (legacyView != null || legacyManage != null) {
                    RolePermissionsTable.insert {
                        it[id] = UUID.randomUUID()
                        it[RolePermissionsTable.roleId] = roleId
                        it[RolePermissionsTable.permission] = Permission.INCOMES.key
                        it[RolePermissionsTable.canView] = legacyView?.get(RolePermissionsTable.canView) ?: false
                        it[RolePermissionsTable.canCreate] = legacyManage?.get(RolePermissionsTable.canCreate) ?: false
                        it[RolePermissionsTable.canEdit] = legacyManage?.get(RolePermissionsTable.canEdit) ?: false
                        it[RolePermissionsTable.canDelete] = legacyManage?.get(RolePermissionsTable.canDelete) ?: false
                    }
                }
            }
        }

        // Preserve access for the existing administrative notification senders.
        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        // Preserve user-level income overrides where the old expense permissions
        // were used to control finance access.
        UsersTable.selectAll().forEach { userRow ->
            val userId = userRow[UsersTable.id].value
            val existingIncomeOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq userId) and
                        (UserPermissionOverridesTable.permission eq Permission.INCOMES.key)
                }
                .limit(1)
                .any()
            if (!existingIncomeOverride) {
                val legacyView = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_ALL.key)
                    }
                    .singleOrNull()
                val legacyManage = UserPermissionOverridesTable.selectAll()
                    .where {
                        (UserPermissionOverridesTable.userId eq userId) and
                            (UserPermissionOverridesTable.permission eq Permission.EXPENSES_MANAGE_ALL.key)
                    }
                    .singleOrNull()

                val canView = legacyView?.get(UserPermissionOverridesTable.canView)
                val canCreate = legacyManage?.get(UserPermissionOverridesTable.canCreate)
                val canEdit = legacyManage?.get(UserPermissionOverridesTable.canEdit)
                val canDelete = legacyManage?.get(UserPermissionOverridesTable.canDelete)
                if (canView != null || canCreate != null || canEdit != null || canDelete != null) {
                    UserPermissionOverridesTable.insert {
                        it[id] = UUID.randomUUID()
                        it[UserPermissionOverridesTable.userId] = userId
                        it[UserPermissionOverridesTable.permission] = Permission.INCOMES.key
                        it[UserPermissionOverridesTable.canView] = canView
                        it[UserPermissionOverridesTable.canCreate] = canCreate
                        it[UserPermissionOverridesTable.canEdit] = canEdit
                        it[UserPermissionOverridesTable.canDelete] = canDelete
                    }
                }
            }
        }

        // Before RBAC existed, the personal timesheet was exposed by a login-only
        // exception. Migrate that exception once to a normal user permission.
        val legacyPersonalTimesheetUserId = UsersTable.selectAll()
            .where { UsersTable.login eq "a.ermashkevich" }
            .singleOrNull()
            ?.get(UsersTable.id)
            ?.value
        if (legacyPersonalTimesheetUserId != null) {
            val existingPersonalOverride = UserPermissionOverridesTable.selectAll()
                .where {
                    (UserPermissionOverridesTable.userId eq legacyPersonalTimesheetUserId) and
                        (UserPermissionOverridesTable.permission eq Permission.PERSONAL_TIMESHEET.key)
                }
                .limit(1)
                .any()
            if (!existingPersonalOverride) {
                UserPermissionOverridesTable.insert {
                    it[id] = UUID.randomUUID()
                    it[UserPermissionOverridesTable.userId] = legacyPersonalTimesheetUserId
                    it[UserPermissionOverridesTable.permission] = Permission.PERSONAL_TIMESHEET.key
                    it[UserPermissionOverridesTable.canView] = true
                    it[UserPermissionOverridesTable.canCreate] = true
                    it[UserPermissionOverridesTable.canEdit] = true
                    it[UserPermissionOverridesTable.canDelete] = true
                }
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
}

/**
 * Existing built-in roles already have a NOTIFICATIONS row with create=false.
 * The generic event/broadcast endpoint is now protected by NOTIFICATIONS.create,
 * so grant that capability to the legacy administrative roles exactly once.
 */
private fun ensureNotificationBroadcastPermissionMigration() {
    transaction {
        exec("""
            CREATE TABLE IF NOT EXISTS application_migrations (
                key VARCHAR(150) PRIMARY KEY,
                applied_at BIGINT NOT NULL
            )
        """.trimIndent())

        val migrationKey = "2026-12-notification-broadcast-permission"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        setOf("superadmin", "admin", "director").forEach { roleName ->
            val roleId = RolesTable.selectAll()
                .where { RolesTable.name eq roleName }
                .singleOrNull()
                ?.get(RolesTable.id)
                ?.value
                ?: return@forEach
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq roleId) and
                    (RolePermissionsTable.permission eq Permission.NOTIFICATIONS.key)
            }) {
                it[RolePermissionsTable.canCreate] = true
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

/**
 * Personal-timesheet access is user-specific, not a role-wide capability.
 * The legacy account receives a user override in the preceding compatibility migration.
 */
private fun ensurePersonalTimesheetDefaultIsUserScoped() {
    transaction {
        val migrationKey = "2026-12-personal-timesheet-user-scope"
        val alreadyApplied = ApplicationMigrationsTable.selectAll()
            .where { ApplicationMigrationsTable.key eq migrationKey }
            .limit(1)
            .any()
        if (alreadyApplied) return@transaction

        val superAdminRoleId = RolesTable.selectAll()
            .where { RolesTable.name eq "superadmin" }
            .singleOrNull()
            ?.get(RolesTable.id)
            ?.value
        if (superAdminRoleId != null) {
            RolePermissionsTable.update({
                (RolePermissionsTable.roleId eq superAdminRoleId) and
                    (RolePermissionsTable.permission eq Permission.PERSONAL_TIMESHEET.key)
            }) {
                it[RolePermissionsTable.canView] = false
                it[RolePermissionsTable.canCreate] = false
                it[RolePermissionsTable.canEdit] = false
                it[RolePermissionsTable.canDelete] = false
            }
        }

        ApplicationMigrationsTable.insert {
            it[key] = migrationKey
            it[appliedAt] = System.currentTimeMillis()
        }
    }
    com.proles.server.config.PermissionMiddleware.invalidateAllCache()
}

private fun ensureChatPermissionForExistingRoles() {
    transaction {
        val chatPermission = Permission.CHAT.key
        RolesTable.selectAll().forEach { roleRow ->
            val roleId = roleRow[RolesTable.id].value
            val exists = RolePermissionsTable.selectAll()
                .where {
                    (RolePermissionsTable.roleId eq roleId) and
                        (RolePermissionsTable.permission eq chatPermission)
                }
                .limit(1)
                .any()
            if (!exists) {
                RolePermissionsTable.insert {
                    it[id] = UUID.randomUUID()
                    it[RolePermissionsTable.roleId] = roleId
                    it[RolePermissionsTable.permission] = chatPermission
                    it[RolePermissionsTable.canView] = true
                    it[RolePermissionsTable.canCreate] = true
                    it[RolePermissionsTable.canEdit] = true
                    it[RolePermissionsTable.canDelete] = true
                }
            }
        }
    }
}
