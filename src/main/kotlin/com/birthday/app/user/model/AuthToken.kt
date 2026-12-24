package com.birthday.app.user.model

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant

/**
 * Токен email-верификации / сброса пароля (таблица `auth_tokens`, PLAN.md §4.7, миграция V4).
 *
 * В БД хранится только ХЭШ токена ([tokenHash]); открытый токен — только в письме.
 * [expiresAt] — обязательный TTL; [usedAt] — одноразовость.
 * FK users → auth_tokens: ON DELETE CASCADE (на уровне БД, в маппинге — голая колонка).
 */
@Entity
@Table(name = "auth_tokens")
class AuthToken {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    // NOT NULL в БД; nullable в Kotlin-типе — lateinit на примитивы не разрешён.
    @Column(name = "user_id", nullable = false)
    var userId: Long? = null

    @JdbcTypeCode(SqlTypes.NAMED_ENUM)
    @Column(name = "type", nullable = false, columnDefinition = "auth_token_type")
    lateinit var type: AuthTokenType

    @Column(name = "token_hash", nullable = false)
    lateinit var tokenHash: String

    @Column(name = "expires_at", nullable = false)
    lateinit var expiresAt: Instant

    @Column(name = "used_at")
    var usedAt: Instant? = null

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    var createdAt: Instant? = null
}