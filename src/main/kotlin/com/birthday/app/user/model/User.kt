package com.birthday.app.user.model

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.CreationTimestamp
import java.time.Instant

/**
 * Учётная запись (таблица `users`, PLAN.md §4.1, миграция V1).
 *
 * Пароль хранится только в виде BCrypt-хэша ([passwordHash], решение §13).
 * [consentGivenAt] — согласие на обработку ПДн (152-ФЗ), ставится самим пользователем.
 * [lastActiveWorkspaceId] — bigint БЕЗ FK (цикл: workspaces создаётся в V2, PLAN.md §4).
 */
@Entity
@Table(name = "users")
class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    @Column(name = "email", nullable = false, unique = true)
    lateinit var email: String

    @Column(name = "password_hash", nullable = false)
    lateinit var passwordHash: String

    @Column(name = "full_name")
    var fullName: String? = null

    @Column(name = "email_verified", nullable = false)
    var emailVerified: Boolean = false

    @Column(name = "consent_given_at")
    var consentGivenAt: Instant? = null

    @Column(name = "last_active_workspace_id")
    var lastActiveWorkspaceId: Long? = null

    /**
     * Супер-администратор проекта (уровень всего сервиса, НЕ роль команды —
     * `workspace_members.role` администрирует только свою команду). Даёт доступ к путям
     * админ-панели `/admin/` с wildcards (роль `ROLE_SUPERADMIN` в SecurityContext).
     * Выдаётся один раз через env `APP_SUPERADMIN_EMAIL` при старте или вручную в БД.
     */
    @Column(name = "is_superadmin", nullable = false)
    var isSuperadmin: Boolean = false

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    var createdAt: Instant? = null
}