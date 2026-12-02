package com.example.prolestimesheet.data.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.prolestimesheet.network.ApiClient
import com.example.prolestimesheet.model.*
import kotlinx.serialization.json.Json
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 🎯 WorkManager worker, который обрабатывает очередь синхронизации.
 * Запускается автоматически при наличии интернета.
 */
class SyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val repository = SyncRepository(context)

    companion object {
        private const val MAX_RETRIES = 10
        private val executionMutex = Mutex()
    }

    override suspend fun doWork(): Result =
        executionMutex.withLock {
            performSync()
        }

    private suspend fun performSync(): Result {
        Log.d("SyncWorker", "🔄 Sync started")

        // Возвращаем незавершённые операции в очередь после внезапного завершения worker.
        repository.resetProcessing()

        // WorkManager может запуститься в новом процессе, где токен ещё не восстановлен в памяти.
        ApiClient.initFromSession(applicationContext)

        // Проверяем, есть ли токен. Очередь остаётся сохранённой до следующего входа.
        if (ApiClient.authToken == null) {
            Log.w("SyncWorker", "⚠️ No auth token, keeping queued operations")
            return Result.success()
        }

        val operations = repository.getPendingOperations()

        if (operations.isEmpty()) {
            Log.d("SyncWorker", "✅ Queue is empty")
            return Result.success()
        }

        Log.d("SyncWorker", "📋 Processing ${operations.size} operations")

        var successCount = 0
        var failCount = 0

        for (op in operations) {
            try {
                repository.markAsProcessing(op.id)
                processOperation(op)
                repository.deleteById(op.id)
                successCount++
                Log.d("SyncWorker", "✅ ${op.operationType} synced successfully")
            } catch (e: Exception) {
                failCount++
                val error = e.message ?: "Unknown error"
                Log.e("SyncWorker", "❌ ${op.operationType} failed: $error")

                // После 10 неудачных попыток операция остаётся в FAILED
                // и доступна для просмотра и ручного повтора из главного экрана.
                repository.markAsFailed(op.id, error, MAX_RETRIES)
            }
        }

        Log.d("SyncWorker", "🏁 Sync finished: $successCount success, $failCount failed")

        // Обрабатываем следующие пакеты больше 50 операций; неудачные попытки
        // автоматически повторяются, пока не достигнут лимита.
        return if (repository.getPendingOperations().isNotEmpty()) Result.retry() else Result.success()
    }

    /**
     * 🎯 Обрабатывает одну операцию из очереди.
     */
    private suspend fun processOperation(op: PendingOperation) {
        when (op.operationType) {

            // ═══════ TIME ENTRIES ═══════
            PendingOperation.OP_CREATE_ENTRY,
            PendingOperation.OP_UPDATE_ENTRY -> {
                val entry = json.decodeFromString<TimeEntry>(op.payload)
                ApiClient.updateEntry(entry).getOrThrow()  // PUT делает upsert
            }

            PendingOperation.OP_DELETE_ENTRY -> {
                val payload = json.decodeFromString<Map<String, String>>(op.payload)
                ApiClient.deleteEntry(payload["entryId"]!!).getOrThrow()
            }

            // ═══════ EXPENSES ═══════
            PendingOperation.OP_CREATE_EXPENSE,
            PendingOperation.OP_UPDATE_EXPENSE -> {
                val expense = json.decodeFromString<Expense>(op.payload)
                ApiClient.updateExpense(expense).getOrThrow()
            }

            PendingOperation.OP_DELETE_EXPENSE -> {
                val payload = json.decodeFromString<Map<String, String>>(op.payload)
                ApiClient.deleteExpense(payload["expenseId"]!!).getOrThrow()
            }

            // ═══════ TRIPS ═══════
            PendingOperation.OP_CREATE_TRIP,
            PendingOperation.OP_UPDATE_TRIP -> {
                val trip = json.decodeFromString<BusinessTrip>(op.payload)
                ApiClient.updateBusinessTrip(trip).getOrThrow()
            }

            PendingOperation.OP_DELETE_TRIP -> {
                val payload = json.decodeFromString<Map<String, String>>(op.payload)
                ApiClient.deleteBusinessTrip(payload["tripId"]!!).getOrThrow()
            }

            // ═══════ VACATIONS ═══════
            PendingOperation.OP_CREATE_VACATION -> {
                val vacation = json.decodeFromString<VacationPeriod>(op.payload)
                ApiClient.submitVacation(vacation).getOrThrow()
            }

            PendingOperation.OP_DELETE_VACATIONS -> {
                val payload = json.decodeFromString<Map<String, String>>(op.payload)
                ApiClient.deleteAllVacations(payload["userId"]!!).getOrThrow()
            }

            // ═══════ DAY OFFS ═══════
            PendingOperation.OP_CREATE_DAYOFF -> {
                val payload = json.decodeFromString<Map<String, String>>(op.payload)
                val dayOff = DayOff(
                    userId = payload["userId"]!!,
                    date = kotlinx.datetime.LocalDate.parse(payload["date"]!!)
                )
                ApiClient.createDayOff(dayOff).getOrThrow()
            }

            PendingOperation.OP_DELETE_DAYOFF -> {
                val payload = json.decodeFromString<Map<String, String>>(op.payload)
                ApiClient.deleteDayOff(
                    payload["userId"]!!,
                    kotlinx.datetime.LocalDate.parse(payload["date"]!!)
                ).getOrThrow()
            }

            // ═══════ PROJECTS ═══════
            PendingOperation.OP_CREATE_PROJECT,
            PendingOperation.OP_UPDATE_PROJECT -> {
                val project = json.decodeFromString<Project>(op.payload)
                ApiClient.updateProject(project).getOrThrow()
            }

            PendingOperation.OP_DELETE_PROJECT -> {
                val payload = json.decodeFromString<Map<String, String>>(op.payload)
                ApiClient.deleteProject(payload["projectId"]!!).getOrThrow()
            }

            else -> throw IllegalArgumentException("Unknown operation type: ${op.operationType}")
        }
    }
}