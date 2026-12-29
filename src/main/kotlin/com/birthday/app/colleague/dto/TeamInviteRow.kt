package com.birthday.app.colleague.dto

/**
 * View-строка входящего приглашения в команду (M10.4) — блок «Приглашения в команду»
 * дашборда. Состав минимальный (паттерн [MemberRow] / MyContributionRow, аудит шаблонов):
 * JPA-сущность [com.birthday.app.tenant.model.WorkspaceMember] в модель не кладётся.
 *
 * - [workspaceName] — название команды (заголовок приглашения);
 * - [token] — персональный invite-токен ЭТОГО пользователя для ссылки `/invite/{token}`
 *   (токен выдан лично ему — допустим в модели, как paymentToken у MyContributionRow;
 *   у истёкших строк ссылка не рендерится — в HTML токен не попадает);
 * - [expired] — токен истёк по TTL (`invite_token_expires_at` < now); legacy-строки
 *   без expiry (null) НЕ считаются истёкшими (семантика гейта claim'а в MemberClaimService).
 *
 * email/vkUserId/userId/inviteTokenExpiresAt и прочие поля сущности НЕ включаются —
 * шаблону достаточно трёх полей выше (email пользователя известен из сессии).
 *
 * Строится [com.birthday.app.colleague.service.MemberService.listPendingInvitesByEmail].
 */
data class TeamInviteRow(
    val workspaceName: String,
    val token: String,
    val expired: Boolean,
)
