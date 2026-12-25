package com.birthday.app.notification.model

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant

/**
 * Запись outbox'а уведомлений (таблица `notification_logs`, PLAN.md §4.6, миграция V7).
 *
 * **Outbox-паттерн:** [status]=PENDING пишется В ТОЙ ЖЕ транзакции, что и бизнес-переход
 * (например, UPCOMING→WISH_REQUESTED); отдельный sender читает PENDING/ERROR с
 * `next_retry_at <= now()` и отправляет с ретраями/backoff (§4.6, §5 M4).
 *
 * **Ключ идемпотентности:** unique `(event_id, member_id, type, remind_no)` — первичное
 * уведомление `remind_no=0`, каждое следующее напоминание — следующий номер; дубли одного
 * напоминания невозможны, а серия напоминаний работает. `enqueue` делает pre-check по этому
 * ключу + ловит [org.springframework.dao.DataIntegrityViolationException] (TOCTOU-гонка) → no-op.
 *
 * **Без колонки payload:** текст/ссылки НЕ хранятся в outbox'е — реконструируются при отправке
 * по [type] (WISH_REQUEST → `/wish/{event.magicToken}` + имя/дата именинника). Это экономит
 * место и исключает рассинхрон между записью в outbox и актуальным состоянием события.
 *
 * [channel]/[status] — нативные PG enum'ы (`notification_channel`/`notification_status`, V7);
 * [type] — обычный VARCHAR (имя enum'ы [NotificationType]). FK на `birthday_events` и
 * `workspace_members` — ON DELETE CASCADE (удаление команды сносит логи, §13.12).
 *
 * [workspaceId]/[eventId]/[memberId] — голые колонки-FK без @ManyToOne (изоляция по workspace
 * не требуется: sender — системный актор без пользовательского контекста; паттерн
 * [com.birthday.app.birthday.model.BirthdayEvent]).
 */
@Entity
@Table(name = "notification_logs")
class NotificationLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    // NOT NULL в БД; nullable в Kotlin-типе — lateinit на примитивы не разрешён
    // (паттерн BirthdayEvent/WorkspaceMember). Пропуск при сохранении падает на FK/NOT NULL БД.
    @Column(name = "event_id", nullable = false)
    var eventId: Long? = null

    @Column(name = "member_id", nullable = false)
    var memberId: Long? = null

    @JdbcTypeCode(SqlTypes.NAMED_ENUM)
    @Column(name = "channel", nullable = false, columnDefinition = "notification_channel")
    var channel: NotificationChannelType = NotificationChannelType.EMAIL

    // VARCHAR (не нативный enum) — храним именем enum'ы NotificationType.
    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false)
    var type: NotificationType = NotificationType.WISH_REQUEST

    // 0 — первичное уведомление, 1..N — повторные напоминания (DEFAULT 0 в V7).
    @Column(name = "remind_no", nullable = false)
    var remindNo: Int = 0

    @JdbcTypeCode(SqlTypes.NAMED_ENUM)
    @Column(name = "status", nullable = false, columnDefinition = "notification_status")
    var status: NotificationStatus = NotificationStatus.PENDING

    // Счётчик попыток доставки (DEFAULT 0 в V7); растёт при каждом ERROR (attempts++).
    @Column(name = "attempts", nullable = false)
    var attempts: Int = 0

    // Следующая попытка (backoff). null — для первичного PENDING и для терминального ERROR
    // (исчерпан max-attempts): терминальная запись НЕ перечитывается sender'ом.
    @Column(name = "next_retry_at")
    var nextRetryAt: Instant? = null

    @Column(name = "error_message")
    var errorMessage: String? = null

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    var createdAt: Instant? = null

    // Проставляется при успешной доставке (status→SENT).
    @Column(name = "sent_at")
    var sentAt: Instant? = null
}
