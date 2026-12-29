package com.birthday.app.user.service

import com.birthday.app.common.EmailNormalizer
import com.birthday.app.user.dto.RegisterForm
import com.birthday.app.user.model.AuthToken
import com.birthday.app.user.model.AuthTokenType
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.AuthTokenRepository
import com.birthday.app.user.repository.UserRepository
import jakarta.servlet.http.HttpSession
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Регистрация и подтверждение email (PLAN.md §5 M1.2, §4.1, §4.7).
 *
 * Регистрация: проверка уникальности email → создание User (BCrypt-хэш, consentGivenAt=now,
 * emailVerified=false) → токен EMAIL_VERIFY (хэш в БД, TTL 24ч) → письмо со ссылкой.
 */
@Service
class UserService(
    private val userRepository: UserRepository,
    private val authTokenRepository: AuthTokenRepository,
    private val passwordEncoder: PasswordEncoder,
    private val emailSender: EmailSender,
    private val authLinkBuilder: AuthLinkBuilder,
    private val userSessionRegistry: UserSessionRegistry,
) {

    /**
     * Регистрирует пользователя. Email нормализуется (trim + lowercase — иначе
     * `User@X.com` и `user@x.com` дали бы две учётки).
     *
     * @throws DuplicateEmailException если email уже занят (контроллер показывает
     *         ошибку поля `email` формы).
     */
    @Transactional
    fun register(form: RegisterForm): User {
        val email = EmailNormalizer.normalize(form.email)
        if (userRepository.existsByEmail(email)) {
            throw DuplicateEmailException()
        }

        val user = userRepository.save(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(form.password)
                fullName = form.fullName?.trim()?.takeIf { it.isNotEmpty() }
                emailVerified = false
                consentGivenAt = Instant.now()
            }
        )

        issueEmailVerifyToken(user)
        return user
    }

    /**
     * Подтверждает email по открытому токену из письма.
     *
     * Валидация: токен найден по хэшу, тип EMAIL_VERIFY, не использован, не истёк.
     * Потребление токена атомарное (M3): условный UPDATE `usedAt` — при параллельном
     * использовании/истечении вернёт 0 строк, верификация не состоится.
     * При успехе: emailVerified=true, usedAt=now.
     *
     * @return true — успех; false — токен недействителен (наружу сообщение одинаково
     *         для всех причин — без уточнений, PLAN §7).
     */
    @Transactional
    fun verifyEmail(rawToken: String): Boolean {
        val token = authTokenRepository.findByTokenHash(AuthTokenCodec.hash(rawToken))
            ?: return false
        if (token.type != AuthTokenType.EMAIL_VERIFY) return false

        val user = userRepository.findById(token.userId!!).orElse(null) ?: return false

        // Атомарное потребление (M3): 0 строк — токен параллельно уже использован/истёк.
        if (authTokenRepository.markUsedIfValid(token.tokenHash, Instant.now()) != 1) return false

        user.emailVerified = true
        return true
    }

    /** Статус верификации email (для бейджа на дашборде; пользователь не найден → false). */
    fun isEmailVerified(email: String): Boolean =
        userRepository.findByEmail(email)?.emailVerified == true

    /**
     * Повторная отправка письма верификации email (M4, PLAN §5 M4): выдаёт НОВЫЙ токен
     * EMAIL_VERIFY (предыдущие неиспользованные гасятся — старые ссылки невалидны, паттерн
     * [PasswordResetService.requestReset]) и отправляет письмо со ссылкой.
     *
     * Для залогиненного пользователя (его же email — кнопка «Отправить письмо повторно» на дашборде).
     * Возвращает, было ли письмо реально отправлено (`false` — email уже подтверждён или
     * пользователь не найден); контроллер во всех случаях даёт **одинаковый общий ответ** (без
     * раскрытия статуса верификации/существования email — PLAN §7, user enumeration).
     */
    @Transactional
    fun resendVerification(userId: Long): Boolean {
        val user = userRepository.findById(userId).orElse(null) ?: return false
        return resendForUnverified(user)
    }

    /**
     * Публичная повторная отправка письма верификации БЕЗ логина (M10.3): резолвит
     * пользователя по email и выполняет тот же flow, что и [resendVerification] (новые
     * EMAIL_VERIFY-токены, старые гасятся, письмо на адрес пользователя).
     *
     * Для уже верифицированного email — no-op. Контроллер во всех случаях (email есть /
     * нет / верифицирован) даёт **одинаковый ответ** (anti-enumeration, паттерн
     * [PasswordResetService.requestReset]).
     */
    @Transactional
    fun resendVerificationByEmail(rawEmail: String) {
        val user = userRepository.findByEmail(EmailNormalizer.normalize(rawEmail)) ?: return
        resendForUnverified(user)
    }

    /**
     * Гасит неиспользованные EMAIL_VERIFY-токены и выдаёт новый (письмо — на [User.email]).
     * Для верифицированного пользователя — no-op (false).
     */
    private fun resendForUnverified(user: User): Boolean {
        if (user.emailVerified) return false
        // Гасим предыдущие неиспользованные EMAIL_VERIFY-токены (старые ссылки — невалидны).
        authTokenRepository.invalidateUnusedByUser(user.id!!, AuthTokenType.EMAIL_VERIFY, Instant.now())
        issueEmailVerifyToken(user)
        return true
    }

    /**
     * Обновляет имя пользователя (M10.2 — редактирование fullName в профиле). Пустое
     * значение (blank) очищает имя — та же семантика, что при регистрации.
     */
    @Transactional
    fun updateFullName(userId: Long, fullName: String?) {
        val user = userRepository.findById(userId).orElse(null) ?: return
        user.fullName = fullName?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Меняет email учётной записи (M10.2 — смена email в профиле). Владение подтверждается
     * текущим паролем.
     *
     * Семантика: email — идентичность логина (UserDetailsService и контроллеры резолвят
     * пользователя по email из аутентификации), поэтому после смены ВСЕ живые сессии
     * гасятся (включая текущую — как в [deleteAccount]): повторный вход — с новым адресом.
     * Старые неиспользованные EMAIL_VERIFY-токены гасятся, письмо со ссылкой уходит
     * НА НОВЫЙ адрес, `emailVerified=false` (новый email требует подтверждения).
     *
     * @throws InvalidPasswordException неверный текущий пароль (или пользователь не найден —
     *         fail-closed: без сверки пароля смена запрещена);
     * @throws DuplicateEmailException новый email уже занят (после нормализации).
     */
    @Transactional
    fun changeEmail(userId: Long, newEmailRaw: String, currentPassword: String) {
        val user = userRepository.findById(userId).orElseThrow { InvalidPasswordException() }
        if (!passwordEncoder.matches(currentPassword, user.passwordHash)) {
            throw InvalidPasswordException()
        }
        val newEmail = EmailNormalizer.normalize(newEmailRaw)
        if (userRepository.existsByEmail(newEmail)) {
            throw DuplicateEmailException()
        }

        user.email = newEmail
        user.emailVerified = false
        // Явный flush ДО побочных эффектов: dirty-check UPDATE users.email ушёл бы на
        // коммите (JPQL-инвалидация токенов и IDENTITY-INSERT работают в других query
        // spaces и его не флашат). Если параллельная регистрация успела занять email
        // между existsByEmail и коммитом, UNIQUE-констрейнт users.email отсёк бы дубль
        // НА КОММИТЕ: транзакция откатилась бы (email не сменился), но письмо с мёртвым
        // токеном уже ушло бы и сессии погасили (in-memory инвалидация не откатывается).
        // flush() поднимает DIV здесь — контроллер переводит его в ошибку поля newEmail.
        userRepository.flush()
        // Письмо подтверждения — на новый адрес (issueEmailVerifyToken шлёт на user.email,
        // который уже обновлён); старые EMAIL_VERIFY-токены невалидны.
        resendForUnverified(user)
        // Email — идентичность логина: сессии со СТАРЫМ email становятся «висящими»
        // (currentUserId/UserSessionTrackingFilter резолвят по email) — гасим все, вход заново.
        userSessionRegistry.invalidateAllForUser(userId)
    }

    /**
     * Меняет пароль учётной записи (M10.2 — смена пароля в профиле). Владение подтверждается
     * текущим паролем; новый пароль хранится только как BCrypt-хэш.
     *
     * Инвалидация сессий: все живые сессии пользователя гасятся, КРОМЕ [keepSession] —
     * текущей (пользователь, сменивший пароль, остаётся в системе; остальные сессии,
     * включая потенциально угнанные, становятся невалидны — как при сбросе пароля).
     *
     * @throws InvalidPasswordException неверный текущий пароль (или пользователь не найден —
     *         fail-closed).
     */
    @Transactional
    fun changePassword(userId: Long, currentPassword: String, newPassword: String, keepSession: HttpSession) {
        val user = userRepository.findById(userId).orElseThrow { InvalidPasswordException() }
        if (!passwordEncoder.matches(currentPassword, user.passwordHash)) {
            throw InvalidPasswordException()
        }
        user.passwordHash = passwordEncoder.encode(newPassword)
        userSessionRegistry.invalidateAllForUserExcept(userId, keepSession)
    }

    /**
     * Удаляет учётную запись пользователя (M6, PLAN.md §5 M6/§13.12 — кнопка «Удалить аккаунт»
     * в профиле). Каскады БД (схема §4): `auth_tokens` — ON DELETE CASCADE (V4);
     * `workspace_members.user_id` — ON DELETE SET NULL (V3): записи-коллеги в командах
     * ОСТАЮТСЯ как данные команды (имя/ДР/email), привязка к аккаунту снимается — решение
     * §13.12: удаление аккаунта не сносит данные команд (для этого — удаление workspace,
     * workspace, [com.birthday.app.tenant.service.WorkspaceService.deleteWorkspace]).
     *
     * Все живые сессии пользователя гасятся ([UserSessionRegistry.invalidateAllForUser]) —
     * включая сессию, выполнившую удаление (дальнейшие запросы — анонимные → /login).
     */
    @Transactional
    fun deleteAccount(userId: Long) {
        userRepository.deleteById(userId)
        userSessionRegistry.invalidateAllForUser(userId)
    }

    /**
     * Удаляет учётную запись с подтверждением паролем (M10.2): перед удалением сверяет
     * [currentPassword] с BCrypt-хэшем ([InvalidPasswordException] при несовпадении или
     * если пользователь не найден — fail-closed). Дальше — тот же flow, что и
     * [deleteAccount] (каскады БД + инвалидация всех сессий, включая текущую).
     */
    @Transactional
    fun deleteAccount(userId: Long, currentPassword: String) {
        val user = userRepository.findById(userId).orElseThrow { InvalidPasswordException() }
        if (!passwordEncoder.matches(currentPassword, user.passwordHash)) {
            throw InvalidPasswordException()
        }
        deleteAccount(userId)
    }

    /** Выдаёт новый токен EMAIL_VERIFY: хэш в БД, открытый токен — только в письме. TTL 24ч. */
    private fun issueEmailVerifyToken(user: User) {
        val rawToken = AuthTokenCodec.newRawToken()
        authTokenRepository.save(
            AuthToken().apply {
                userId = user.id
                type = AuthTokenType.EMAIL_VERIFY
                tokenHash = AuthTokenCodec.hash(rawToken)
                expiresAt = Instant.now().plus(VERIFY_TOKEN_TTL_HOURS, ChronoUnit.HOURS)
            }
        )
        emailSender.sendVerification(user.email, authLinkBuilder.verificationLink(rawToken))
    }

    companion object {
        /** TTL токена email-верификации — 24 часа (PLAN §7: TTL обязателен). */
        const val VERIFY_TOKEN_TTL_HOURS = 24L
    }
}
