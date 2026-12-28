package com.birthday.app.notification

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.model.NotificationLog
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.payment.model.Contribution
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

    /**
     * Уведомление treasurer'у [NotificationType.TRANSFER_SENT], что плательщик [contribution]
     * отметил перевод (M7.5, §0.2 п.6): «{плательщик} отметил перевод N ₽ на ДР {имя} —
     * подтвердите в таблице сбора» + ссылка на collections события. Контент реконструируется
     * [NotificationContentBuilder.prepareTransferSent] по взносу.
     *
     * **Ключ идемпотентности:** `(event, treasurer, TRANSFER_SENT, remind_no = contribution_id)`
     * (фиксация решения — отчёт M7.5). Обоснование: все плательщики одного события уведомляют
     * ОДНОГО treasurer'а, поэтому ключ обязан различать взносы — `contribution_id` (PK, стабилен,
     * уникален) даёт детерминированный дедуп: повторный markSent того же взноса отклоняется уникатом
     * V7, разные взносы — разные записи. Фиксированный `remind_no=0` схлопнул бы все взносы сбора
     * в одну запись; счётчик «max+1» проиграл бы гонку (lost notification). Схема ключа выражена
     * в коде — [TransferSentKey] (сужение Long → INT fail-loud, NIT-1 ревью M7.5).
     *
     * @return созданная запись или `null` (уведомление уже в outbox'е).
     */
    fun enqueueTransferSent(
        event: BirthdayEvent,
        treasurer: WorkspaceMember,
        contribution: Contribution,
    ): NotificationLog? =
        outbox.enqueue(
            eventId = event.id!!,
            memberId = treasurer.id!!,
            type = NotificationType.TRANSFER_SENT,
            channel = chooseChannel(treasurer),
            remindNo = TransferSentKey.remindNoOf(contribution.id!!),
        )
}
