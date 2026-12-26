package com.birthday.app.user.service

import com.birthday.app.common.EmailNormalizer
import com.birthday.app.user.model.AuthToken
import com.birthday.app.user.model.AuthTokenType
import com.birthday.app.user.repository.AuthTokenRepository
import com.birthday.app.user.repository.UserRepository
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Сброс пароля через токен из `auth_tokens` (PLAN.md §5 M1.2, §7: хэш, TTL, одноразовость).
 *
 * requestReset всегда даёт одинаковый ответ (защита от user enumeration);
 * resetPassword валидирует токен и меняет пароль на BCrypt-хэш.
 *
 * **Инвалидация живых сессий (M6, PLAN.md §5 M6):** после успешной смены пароля все живые
 * сессии пользователя гасятся ([UserSessionRegistry.invalidateAllForUser]) — сессию, угнанную
 * до сброса, больше нельзя использовать. Ограничение M1.2 («сессии после сброса НЕ
 * инвалидируются») закрыто.
 */
@Service
class PasswordResetService(
    private val userRepository: UserRepository,
    private val authTokenRepository: AuthTokenRepository,
    private val passwordEncoder: PasswordEncoder,
    private val emailSender: EmailSender,
    private val authLinkBuilder: AuthLinkBuilder,
    private val userSessionRegistry: UserSessionRegistry,
) {

    /**
     * Создаёт токен PASSWORD_RESET (TTL 1ч) и отправляет письмо, если email существует.
     * Email нормализуется (trim + lowercase — регистронезависимый поиск).
     *
     * Предыдущие неиспользованные токены сброса этого пользователя гасятся: повторный
     * запрос не должен оставлять старую ссылку рабочей.
     *
     * Для несуществующего email — тихий выход: наружу ответ всегда одинаковый
     * («если адрес есть в системе — письмо отправлено»), иначе по времени/поведению
     * можно было бы перебирать существующие email (user enumeration, PLAN §7).
     */
    @Transactional
    fun requestReset(email: String) {
        val user = userRepository.findByEmail(EmailNormalizer.normalize(email)) ?: return

        // Гасим предыдущие неиспользованные PASSWORD_RESET-токены (старые ссылки — невалидны).
        authTokenRepository.invalidateUnusedByUser(
            user.id!!, AuthTokenType.PASSWORD_RESET, Instant.now()
        )

        val rawToken = AuthTokenCodec.newRawToken()
        authTokenRepository.save(
            AuthToken().apply {
                userId = user.id
                type = AuthTokenType.PASSWORD_RESET
                tokenHash = AuthTokenCodec.hash(rawToken)
                expiresAt = Instant.now().plus(RESET_TOKEN_TTL_HOURS, ChronoUnit.HOURS)
            }
        )
        emailSender.sendPasswordReset(user.email, authLinkBuilder.passwordResetLink(rawToken))
    }

    /**
     * Проверяет валидность токена сброса НЕ потребляя его (для GET-формы: сразу показать
     * сообщение вместо формы, если токен негоден). Логика та же, что у [resetPassword].
     */
    fun isResetTokenValid(rawToken: String): Boolean = findValidResetToken(rawToken) != null

    /**
     * Меняет пароль по открытому токену.
     *
     * Валидация токена: найден по хэшу, тип PASSWORD_RESET, не использован, не истёк.
     * Потребление токена атомарное (M3): условный UPDATE `usedAt`; при параллельном
     * использовании/истечении — [InvalidAuthTokenException].
     * При успехе: passwordHash=BCrypt(новый пароль), usedAt=now (одноразовость).
     *
     * @throws InvalidAuthTokenException токен недействителен (сообщение одинаковое
     *         для всех причин).
     */
    @Transactional
    fun resetPassword(rawToken: String, newPassword: String) {
        val token = findValidResetToken(rawToken) ?: throw InvalidAuthTokenException()
        val user = userRepository.findById(token.userId!!).orElse(null)
            ?: throw InvalidAuthTokenException()

        // Атомарное потребление (M3): 0 строк — токен параллельно уже использован/истёк.
        if (authTokenRepository.markUsedIfValid(token.tokenHash, Instant.now()) != 1) {
            throw InvalidAuthTokenException()
        }
        user.passwordHash = passwordEncoder.encode(newPassword)
        // M6 (PLAN.md §5 M6): гасим ВСЕ живые сессии пользователя — угнанная до сброса сессия
        // должна стать невалидной (иначе атакующий сохраняет доступ при уже новом пароле).
        userSessionRegistry.invalidateAllForUser(user.id!!)
    }

    /**
     * Находит валидный токен PASSWORD_RESET по открытому значению: по хэшу, тип совпадает,
     * не использован, не истёк. Возвращает null при любом несоответствии (без уточнений —
     * наружу сообщение одинаково для всех причин, PLAN §7).
     */
    private fun findValidResetToken(rawToken: String): AuthToken? {
        val token = authTokenRepository.findByTokenHash(AuthTokenCodec.hash(rawToken)) ?: return null
        if (token.type != AuthTokenType.PASSWORD_RESET) return null
        if (token.usedAt != null) return null
        if (!token.expiresAt.isAfter(Instant.now())) return null
        return token
    }

    companion object {
        /** TTL токена сброса пароля — 1 час (PLAN §7: TTL обязателен). */
        const val RESET_TOKEN_TTL_HOURS = 1L
    }
}
