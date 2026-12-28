package com.birthday.app.colleague.dto

import com.birthday.app.tenant.model.WorkspaceMemberRole
import java.time.Instant
import java.time.LocalDate

/**
 * View-строка коллеги для моделей шаблонов (PLAN.md §5 M8.4 — аудит безопасности шаблонов,
 * §7 «DTO вместо JPA-сущностей в модели»): JPA-сущность
 * [com.birthday.app.tenant.model.WorkspaceMember] с `inviteToken`/`inviteTokenExpiresAt`/
 * `vkUserId` в модель НЕ кладётся (соглашение AGENTS.md: DTO для внешних интерфейсов;
 * токены/хеши не должны попадать в модель/HTML).
 *
 * Строится [com.birthday.app.colleague.service.MemberService.listMembers]; используется в
 * моделях: список коллег (`user/members/list`), кандидаты treasurer'а (`user/events/detail`),
 * выбор именинника (`admin/events/new`).
 *
 * Для предзаполнения формы правки (нужен `notifyChannels`, которого в строке списка нет)
 * контроллер использует [com.birthday.app.colleague.service.MemberService.findMemberForEdit]
 * — сущность остаётся внутренней, в модель не попадает.
 */
data class MemberRow(
    val id: Long,
    val displayName: String,
    val birthDate: LocalDate,
    val email: String?,
    val role: WorkspaceMemberRole,
    /**
     * Время отправки инвайта (null — не отправлялся либо уже заявлен). В шаблон контроллер
     * кладёт пред-форматированную строку (карта `inviteSentAtFormatted`, TZ workspace) —
     * `#temporals` в проекте не подключён.
     */
    val inviteSentAt: Instant?,
    /**
     * Коллега заявлен пользователем (`WorkspaceMember.userId != null`) — бейджи
     * «активирован»/«не активировал» в списке коллег. Сырой `userId` не раскрывается.
     */
    val claimed: Boolean,
    /**
     * VK подключён (`WorkspaceMember.vkUserId != null`) — бейджи «подключён»/«ожидает»
     * в списке коллег. Сырой `vkUserId` НЕ раскрывается: шаблону достаточно факта
     * подключения (аудит §8.4 — минимальный DTO; идентификатор VK — ПДн).
     */
    val vkConnected: Boolean,
)
