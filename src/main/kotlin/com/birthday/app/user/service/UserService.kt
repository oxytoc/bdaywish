package com.birthday.app.user.service

import com.birthday.app.common.EmailNormalizer
import com.birthday.app.user.dto.RegisterForm
import com.birthday.app.user.model.AuthToken
import com.birthday.app.user.model.AuthTokenType
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.AuthTokenRepository
import com.birthday.app.user.repository.UserRepository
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
        if (user.emailVerified) return false
        // Гасим предыдущие неиспользованные EMAIL_VERIFY-токены (старые ссылки — невалидны).
        authTokenRepository.invalidateUnusedByUser(user.id!!, AuthTokenType.EMAIL_VERIFY, Instant.now())
        issueEmailVerifyToken(user)
        return true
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
