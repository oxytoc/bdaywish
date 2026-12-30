package com.birthday.app.colleague.service

import com.birthday.app.colleague.dto.ClaimForm
import com.birthday.app.common.EmailNormalizer
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.DuplicateEmailException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Claim-flow: активация коллеги по инвайту `/invite/{token}` (согласие на ПДн ставит сам коллега).
 *
 * Одноразовость токена: после claim'а `invite_token` гасится (→ null), повторное использование
 * ведёт к [InvalidInviteException] (поиск идёт по текущему токену, под pessimistic-локом, [WorkspaceMemberRepository.findByInviteTokenForUpdate], гонка параллельных claim'ов сериализуется, второй видит погашенный токен).
 *
 * **email_verified=true при claim**: переход по персональной
 * ссылке `/invite/{token}` из письма на email коллеги подтверждает владение адресом — поэтому
 * аккаунт создаётся сразу верифицированным (отдельная verify-почта не требуется).
 *
 * VK-стаб ([ClaimForm.vkUserId]/[vkMessagesAllowed]): в проде будет VK ID OAuth + разрешение
 * сообщений боту. Если vkUserId задан — сохраняем его и флаг разрешения.
 */
@Service
class MemberClaimService(
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val userRepository: UserRepository,
    private val passwordEncoder: PasswordEncoder,
) {

    /**
     * Активация по инвайту (публичный POST, коллега ЕЩЁ БЕЗ аккаунта): создаёт User
     * (email из member, BCrypt, email_verified=true, consent_given_at=now, опц. fullName),
     * привязывает member.user_id, гасит invite_token (и TTL — inviteTokenExpiresAt), сохраняет VK-стаб.
     *
     * @throws InvalidInviteException токен не найден / уже погашен / member активирован.
     * @throws DuplicateEmailException email member'а уже занят (защита; GET обычно редиректит на логин).
     */
    @Transactional
    fun claim(rawToken: String, form: ClaimForm): WorkspaceMember {
        val member = requireActiveInvite(rawToken)
        val email = member.email?.let { EmailNormalizer.normalize(it) }
            ?: throw InvalidInviteException()
        if (userRepository.findByEmail(email) != null) {
            throw DuplicateEmailException()
        }

        val user = userRepository.save(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(form.password)
                fullName = form.fullName?.trim()?.takeIf { it.isNotEmpty() }
                // Переход по персональной ссылке из письма подтверждает владение email.
                emailVerified = true
                consentGivenAt = Instant.now()
            }
        )

        member.userId = user.id
        member.inviteToken = null // погашение: одноразовость
        member.inviteTokenExpiresAt = null // токен израсходован — TTL больше не релевантен
        applyVkStub(member, form.vkUserId, form.vkMessagesAllowed)
        return member // dirty checking персистит в @Transactional
    }

    /**
     * Привязка УЖЕ существующего User к member'у (коллега вошёл по saved-request после логина
     * на `/invite/{token}`; согласие уже дано при регистрации → `consent_given_at != null`).
     * Гасит invite_token (и TTL — inviteTokenExpiresAt), сохраняет VK-стаб из формы (если задан).
     *
     * @throws InvalidInviteException токен не найден / уже погашен / member активирован.
     */
    @Transactional
    fun linkExisting(member: WorkspaceMember, user: User, vkUserId: Long?, vkMessagesAllowed: Boolean): WorkspaceMember {
        val managed = requireActiveInvite(member.inviteToken ?: throw InvalidInviteException())
        managed.userId = user.id
        managed.inviteToken = null
        managed.inviteTokenExpiresAt = null // токен израсходован — TTL больше не релевантен
        applyVkStub(managed, vkUserId, vkMessagesAllowed)
        return managed
    }

    /**
     * Проверяет, что токен ведёт на непривязанного member'а; иначе [InvalidInviteException].
     * Поиск — с pessimistic-локом строки ([WorkspaceMemberRepository.findByInviteTokenForUpdate]): параллельные claim'ы одного токена сериализуются, второй видит уже погашенный
     * токен (после READ COMMITTED-повторного чтения под локом invite_token = null).
     *
     * TTL (V9): истёкший `invite_token_expires_at` → [InviteExpiredException]
     * (подкласс [InvalidInviteException] — понятное сообщение «приглашение истекло» в UI).
     * `inviteTokenExpiresAt == null` (legacy-строка до V9 без токена / defensive) — не считается
     * истёкшим: backfill V9 выставляет expiry всем строкам с токеном, новые токены всегда с TTL.
     */
    private fun requireActiveInvite(rawToken: String): WorkspaceMember {
        val member = workspaceMemberRepository.findByInviteTokenForUpdate(rawToken) ?: throw InvalidInviteException()
        if (member.userId != null || member.inviteToken == null) throw InvalidInviteException()
        val expiresAt = member.inviteTokenExpiresAt
        if (expiresAt != null && expiresAt.isBefore(Instant.now())) throw InviteExpiredException()
        return member
    }

    /**
     * VK-стаб: сохраняем vk_user_id + разрешение только если ID задан (иначе канал не подключаем).
     * Инвариант: vk_user_id > 0, если задан (валидируется контроллером в обеих ветках, [require], защита от Programmistake, чтобы отрицательный/нулевой ID не персистился).
     */
    private fun applyVkStub(member: WorkspaceMember, vkUserId: Long?, vkMessagesAllowed: Boolean) {
        if (vkUserId != null) {
            require(vkUserId > 0) { "vkUserId должен быть положительным числом" }
            member.vkUserId = vkUserId
            member.vkMessagesAllowed = vkMessagesAllowed
        }
    }
}
