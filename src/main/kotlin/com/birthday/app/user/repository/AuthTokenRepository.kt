package com.birthday.app.user.repository

import com.birthday.app.user.model.AuthToken
import com.birthday.app.user.model.AuthTokenType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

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

    /**
     * Атомарная пометка токена использованным (M3, TOCTOU): условный UPDATE срабатывает
     * только если токен ещё не использован и не истёк. Возвращает число изменённых строк:
     * 1 — успех; 0 — токен параллельно уже использован/истёк (сервис проверяет rows == 1
     * и отказывает). Чистый setter `usedAt` через entity допускал гонку «прочитал → записал».
     */
    @Modifying
    @Transactional
    @Query(
        "update AuthToken t set t.usedAt = :now " +
            "where t.tokenHash = :hash and t.usedAt is null and t.expiresAt > :now"
    )
    fun markUsedIfValid(@Param("hash") tokenHash: String, @Param("now") now: Instant): Int

    /**
     * Гасит все неиспользованные токены данного типа пользователя (при повторном
     * requestReset старые токены сброса не должны оставаться рабочими).
     * Возвращает число погашенных токенов.
     */
    @Modifying
    @Transactional
    @Query(
        "update AuthToken t set t.usedAt = :now " +
            "where t.userId = :userId and t.type = :type and t.usedAt is null"
    )
    fun invalidateUnusedByUser(
        @Param("userId") userId: Long,
        @Param("type") type: AuthTokenType,
        @Param("now") now: Instant,
    ): Int
}
