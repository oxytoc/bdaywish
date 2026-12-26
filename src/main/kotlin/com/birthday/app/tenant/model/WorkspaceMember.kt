package com.birthday.app.tenant.model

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
import java.time.LocalDate

/**
 * Коллега в команде (таблица `workspace_members`, PLAN.md §4.3, миграция V3).
 *
 * Claim-flow + 152-ФЗ (§13.1): админ заводит member с минимальным набором (имя, ДР,
 * рабочий email); [userId] null до активации по /invite/{token}.
 * [workspaceId]/[userId] — голые колонки-FK без @ManyToOne (изоляция по workspace_id
 * на уровне репозиториев; ассоциации не нужны для M1).
 */
@Entity
@Table(name = "workspace_members")
class WorkspaceMember {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    // NOT NULL в БД; nullable в Kotlin-типе — lateinit на примитивы не разрешён.
    // Пропуск при сохранении падает на FK/NOT NULL БД (fail loud).
    @Column(name = "workspace_id", nullable = false)
    var workspaceId: Long? = null

    @Column(name = "user_id", nullable = true)
    var userId: Long? = null

    @Column(name = "display_name", nullable = false)
    lateinit var displayName: String

    @JdbcTypeCode(SqlTypes.NAMED_ENUM)
    @Column(name = "role", nullable = false, columnDefinition = "workspace_member_role")
    var role: WorkspaceMemberRole = WorkspaceMemberRole.MEMBER

    @Column(name = "birth_date", nullable = false)
    lateinit var birthDate: LocalDate

    @Column(name = "email")
    var email: String? = null

    @Column(name = "invite_token", unique = true)
    var inviteToken: String? = null

    /**
     * TTL инвайт-токена (PLAN.md §5 M6, §13.13, миграция V9; §7 «TTL обязателен»). Выставляется
     * при генерации токена (создание member'а / CSV-импорт / resend) = now + 7 дней; claim по
     * истёкшему токену отклоняется ([com.birthday.app.colleague.service.MemberClaimService]).
     * Nullable: у погашенных инвайтов (после claim `inviteToken = null`) TTL не нужен.
     * Хранение — ОТКРЫТЫЙ токен (решение M6, задокументировано в PLAN.md §13.13): одноразовость
     * гашением после claim + resend-замена + rate-limit /invite — хэш не вводится.
     */
    @Column(name = "invite_token_expires_at")
    var inviteTokenExpiresAt: Instant? = null

    @Column(name = "invite_sent_at")
    var inviteSentAt: Instant? = null

    @Column(name = "vk_user_id")
    var vkUserId: Long? = null

    @Column(name = "vk_messages_allowed", nullable = false)
    var vkMessagesAllowed: Boolean = false

    // Выбор каналов уведомлений (EMAIL/VK) — нативный PG text[] (V3).
    // ВАЖНО (резерв, бонус ревью M4): поле пишут админские UI'ы, но на диспетчеризацию M4
    // НЕ влияет — канал выбирается АВТО-правилом [com.birthday.app.notification.NotificationDispatcher.chooseChannel]
    // (`vkUserId != null && vkMessagesAllowed` → VK, иначе Email); notify_channels в выборе
    // НЕ участвует. Учёт поля при диспетчеризации — отдельный milestone (см. примечание M4 в PLAN.md,
    // чтобы не было ложных ожиданий от UI).
    // Важно: in-place мутация списка (add/remove) НЕ триггерит dirty checking Hibernate —
    // ARRAY это basic value type; список нужно переприсваивать целиком (важно для M4).
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "notify_channels", columnDefinition = "text[]")
    var notifyChannels: List<String> = emptyList()

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    var createdAt: Instant? = null
}