package com.birthday.app.user.repository

import com.birthday.app.user.model.AuthToken
import com.birthday.app.user.model.AuthTokenType
import org.springframework.data.jpa.repository.JpaRepository

/**
 * Репозиторий токенов верификации/сброса пароля (PLAN.md §4.7).
 * В БД только хэши токенов — поиск идёт по [tokenHash].
 */
interface AuthTokenRepository : JpaRepository<AuthToken, Long> {

    fun findByUserIdAndType(userId: Long, type: AuthTokenType): List<AuthToken>

    /**
     * У token_hash нет UNIQUE-констрейнта в V4 — уникальность обеспечивается
     * криптостойкой случайностью хэша (правило 4, AGENTS.md). При дублях Spring Data
     * выбросит IncorrectResultSizeDataAccessException (fail loud, а не тихо вернёт первый).
     */
    fun findByTokenHash(tokenHash: String): AuthToken?
}