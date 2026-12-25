package com.birthday.app.notification

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.model.NotificationLog
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.tenant.model.WorkspaceMember
import org.springframework.stereotype.Component

/**
 * Выбор канала уведомления на member'а (PLAN.md §5 M4, §8) + постановка в outbox.
 *
 * **Правило выбора канала:** VK, если у коллеги задан `vk_user_id` И дано разрешение на сообщения
 * от сообщества (`vk_messages_allowed == true`); иначе Email. Разрешение даёт сам коллега при
 * claim-flow / «Подключить VK» в профиле (152-ФЗ / §8) — без него сообщество не может писать
 * пользователю, поэтому fallback на Email.
 *
 * Канал фиксируется в outbox-записи при [enqueueWishRequest]; если VK-доставка потом падает
 * терминально, sender переписывает запись на Email (§8 — см.
 * [com.birthday.app.notification.repository.NotificationLogRepository.fallbackToEmail]).
 */
@Component
class NotificationDispatcher(
    private val outbox: NotificationOutboxService,
) {

    /**
     * Возвращает канал доставки для [member]: VK при `vkUserId != null && vkMessagesAllowed`,
     * иначе EMAIL.
     */
    fun chooseChannel(member: WorkspaceMember): NotificationChannelType =
        if (member.vkUserId != null && member.vkMessagesAllowed) {
            NotificationChannelType.VK
        } else {
            NotificationChannelType.EMAIL
        }

    /**
     * Ставит в outbox уведомление [NotificationType.WISH_REQUEST] имениннику события [event]
     * (получатель — [birthdayMember]); канал выбирается по VK-правилу выше. Идемпотентно по
     * `(event, member, WISH_REQUEST, remindNo)` — повторный вызов не дублирует запись.
     *
     * @return созданная запись или `null` (уведомление уже в outbox'е).
     */
    fun enqueueWishRequest(event: BirthdayEvent, birthdayMember: WorkspaceMember, remindNo: Int = 0): NotificationLog? =
        outbox.enqueue(
            eventId = event.id!!,
            memberId = birthdayMember.id!!,
            type = NotificationType.WISH_REQUEST,
            channel = chooseChannel(birthdayMember),
            remindNo = remindNo,
        )

    /**
     * Первичное уведомление о старте сбора [NotificationType.FUNDRAISING_START] плательщику
     * события [event] (§6 сценарий 3, M5): сумма, эффективные реквизиты treasurer'а и
     * персональная ссылка `/pay/{payment_token}` (контент реконструируется
     * [NotificationContentBuilder] по взносу плательщика). `remindNo=0` — первичное.
     * Идемпотентно по `(event, member, FUNDRAISING_START, remindNo)`.
     */
    fun enqueueFundraisingStart(event: BirthdayEvent, payer: WorkspaceMember, remindNo: Int = 0): NotificationLog? =
        outbox.enqueue(
            eventId = event.id!!,
            memberId = payer.id!!,
            type = NotificationType.FUNDRAISING_START,
            channel = chooseChannel(payer),
            remindNo = remindNo,
        )

    /**
     * Напоминание о неоплаченном взносе [NotificationType.PAYMENT_REMINDER] плательщику события
     * [event] (§5 M5, M5): «вы ещё не отметили перевод» + реквизиты + `/pay`-ссылка.
     * `remindNo` инкрементируется кроном (1 + число существующих PAYMENT_REMINDER пары).
     */
    fun enqueuePaymentReminder(event: BirthdayEvent, payer: WorkspaceMember, remindNo: Int): NotificationLog? =
        outbox.enqueue(
            eventId = event.id!!,
            memberId = payer.id!!,
            type = NotificationType.PAYMENT_REMINDER,
            channel = chooseChannel(payer),
            remindNo = remindNo,
        )
}
