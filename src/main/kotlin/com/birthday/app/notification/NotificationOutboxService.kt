package com.birthday.app.notification

import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.model.NotificationLog
import com.birthday.app.notification.model.NotificationStatus
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * Outbox-очередь уведомлений (PLAN.md §4.6, §5 M4).
 *
 * [enqueue] пишется **В ТОЙ ЖЕ транзакции**, что и бизнес-переход (например, UPCOMING→WISH_REQUESTED):
 * запись PENDING фиксируется атомарно с переходом, отдельный sender ([NotificationSender]) позже
 * читает её и доставляет. Это гарантирует, что уведомление не потеряется, даже если отправка падает.
 *
 * **Идемпотентность** по unique-ключу `(event_id, member_id, type, remind_no)` (V7):
 * (1) prelim-проверка [NotificationLogRepository.existsByEventIdAndMemberIdAndTypeAndRemindNo];
 * (2) финальный guard — ловля [DataIntegrityViolationException] на INSERT (TOCTOU-гонка между
 * проверкой и вставкой) → no-op. Повторный `enqueue` того же ключа не создаёт дубль.
 *
 * Возвращает созданную запись или `null`, если уведомление уже есть (идемпотентный no-op).
 */
@Service
class NotificationOutboxService(
    private val repository: NotificationLogRepository,
) {

    /**
     * Ставит уведомление в outbox (status=PENDING) в текущей транзакции.
     *
     * @param remindNo 0 — первичное уведомление, 1..N — повторные напоминания (серия через
     *         разные `remind_no` не блокируется уникатом — ключ включает `remind_no`).
     * @return созданная [NotificationLog] или `null`, если such `(event, member, type, remindNo)` уже есть.
     */
    @Transactional
    fun enqueue(
        eventId: Long,
        memberId: Long,
        type: NotificationType,
        channel: NotificationChannelType,
        remindNo: Int = 0,
    ): NotificationLog? {
        // (1) Prelim-проверка ключа идемпотентности — основной guard дублей.
        if (repository.existsByEventIdAndMemberIdAndTypeAndRemindNo(eventId, memberId, type, remindNo)) {
            return null
        }
        val log = NotificationLog().apply {
            this.eventId = eventId
            this.memberId = memberId
            this.channel = channel
            this.type = type
            this.remindNo = remindNo
            status = NotificationStatus.PENDING
            attempts = 0
        }
        // (2) Финальный guard — unique-констрейнт V7 отклоняет TOCTOU-гонку (паттерн
        // EventService.createEvent / MemberService.createMember): ловим и делаем no-op.
        return try {
            repository.save(log)
        } catch (e: DataIntegrityViolationException) {
            null
        }
    }
}
