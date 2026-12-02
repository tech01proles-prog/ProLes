package com.proles.server.config

import com.proles.server.data.*
import com.proles.server.model.Permission
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Middleware для проверки прав доступа (RBAC).
 *
 * Логика:
 * 1. Сначала проверяем персональные override'ы пользователя
 * 2. Если override нет — берём права из роли пользователя
 * 3. Супер-админы (role = "superadmin") имеют все права
 */
object PermissionMiddleware {

    // 🚀 Кеш прав: userId -> Map<permissionKey, Actions>
    // Обновляется раз в 60 секунд или при изменении прав
    private val cache = ConcurrentHashMap<UUID, CachedPermissions>()
    private const val CACHE_TTL_MS = 60_000L

    private data class CachedPermissions(
        val permissions: Map<String, Actions>,
        val role: String,
        val timestamp: Long
    )

    private data class Actions(
        val canView: Boolean,
        val canCreate: Boolean,
        val canEdit: Boolean,
        val canDelete: Boolean
    )

    /**
     * Главная функция проверки прав.
     * Возвращает true, если доступ разрешён, false — если запрещён (и сам отправляет 403).
     */
    suspend fun ApplicationCall.checkPermission(
        permission: Permission,
        action: String = "view"
    ): Boolean {
        val session = SessionManager.validate(request.headers["X-Session-Token"])
        if (session == null) {
            respond(HttpStatusCode.Unauthorized, "Session expired")
            return false
        }

        val allowed = hasPermission(session.userId, permission, action)
        if (!allowed) {
            respond(
                HttpStatusCode.Forbidden,
                mapOf(
                    "error" to "access_denied",
                    "permission" to permission.key,
                    "action" to action,
                    "message" to "У вас нет прав на действие: ${permission.displayName} ($action)"
                )
            )
            return false
        }
        return true
    }

    /**
     * Единая проверка прав для маршрутов, которым нужно самостоятельно
     * выбрать ответ HTTP (например, вернуть Forbidden внутри транзакции).
     */
    fun hasPermission(userId: UUID, permission: Permission, action: String): Boolean {
        val role = getUserRole(userId)
        if (role == "superadmin") return true
        val actions = getPermissionsForUser(userId, role)[permission.key] ?: return false
        return when (action) {
            "view" -> actions.canView
            "create" -> actions.canCreate
            "edit" -> actions.canEdit
            "delete" -> actions.canDelete
            else -> false
        }
    }

    fun canView(userId: UUID, permission: Permission): Boolean =
        hasPermission(userId, permission, "view")

    fun canCreate(userId: UUID, permission: Permission): Boolean =
        hasPermission(userId, permission, "create")

    fun canEdit(userId: UUID, permission: Permission): Boolean =
        hasPermission(userId, permission, "edit")

    fun canDelete(userId: UUID, permission: Permission): Boolean =
        hasPermission(userId, permission, "delete")

    private fun getUserRole(userId: UUID): String =
        transaction {
            UsersTable.selectAll().where { UsersTable.id eq userId }
                .singleOrNull()?.get(UsersTable.role)?.trim()?.lowercase() ?: "employee"
        }

    /**
     * Публичный метод для API: возвращает права пользователя.
     * Роль всегда читается из БД, а не берётся из потенциально устаревшей сессии.
     */
    fun getPermissionsPublic(userId: UUID, role: String): Map<String, Map<String, Boolean>> {
        val currentRole = getUserRole(userId)
        val actions = getPermissionsForUser(userId, currentRole)
        return actions.mapValues { (_, a) ->
            mapOf(
                "canView" to a.canView,
                "canCreate" to a.canCreate,
                "canEdit" to a.canEdit,
                "canDelete" to a.canDelete
            )
        }
    }

    /**
     * Получение всех прав пользователя с кешированием.
     */
    private fun getPermissionsForUser(
        userId: UUID,
        role: String
    ): Map<String, Actions> {
        val normalizedRole = role.trim().lowercase()
        val now = System.currentTimeMillis()
        val cached = cache[userId]

        if (
            cached != null &&
            cached.role == normalizedRole &&
            (now - cached.timestamp) < CACHE_TTL_MS
        ) {
            return cached.permissions
        }

        val permissions = transaction { loadPermissionsFromDb(userId, normalizedRole) }
        cache[userId] = CachedPermissions(permissions, normalizedRole, now)
        return permissions
    }

    /**
     * Загрузка прав из БД: сначала override'ы, затем роль.
     */
    private fun loadPermissionsFromDb(userId: UUID, role: String): Map<String, Actions> {
        val result = mutableMapOf<String, Actions>()

        // 1. Получаем права роли
        val rolePermissions = (RolePermissionsTable innerJoin RolesTable)
            .selectAll()
            .where { RolesTable.name eq role }
            .toList()

        rolePermissions.forEach { row ->
            val key = row[RolePermissionsTable.permission]
            result[key] = Actions(
                canView = row[RolePermissionsTable.canView],
                canCreate = row[RolePermissionsTable.canCreate],
                canEdit = row[RolePermissionsTable.canEdit],
                canDelete = row[RolePermissionsTable.canDelete]
            )
        }

        // 2. Применяем override'ы пользователя (только те, что не null)
        val overrides = UserPermissionOverridesTable.selectAll()
            .where { UserPermissionOverridesTable.userId eq userId }
            .toList()

        overrides.forEach { row ->
            val key = row[UserPermissionOverridesTable.permission]
            val current = result[key] ?: Actions(false, false, false, false)

            result[key] = Actions(
                canView = row[UserPermissionOverridesTable.canView] ?: current.canView,
                canCreate = row[UserPermissionOverridesTable.canCreate] ?: current.canCreate,
                canEdit = row[UserPermissionOverridesTable.canEdit] ?: current.canEdit,
                canDelete = row[UserPermissionOverridesTable.canDelete] ?: current.canDelete
            )
        }

        return result
    }

    /**
     * Сброс кеша прав конкретного пользователя.
     * Вызывайте после изменения прав через UI.
     */
    fun invalidateUserCache(userId: UUID) {
        cache.remove(userId)
    }

    /**
     * Сброс всего кеша (например, после изменения ролей).
     */
    fun invalidateAllCache() {
        cache.clear()
    }
}