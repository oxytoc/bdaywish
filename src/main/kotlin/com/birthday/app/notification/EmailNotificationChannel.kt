package com.birthday.app.notification

import com.birthday.app.notification.delivery.NotificationDelivery
import com.birthday.app.notification.model.NotificationChannelType
import org.springframework.stereotype.Component

/**
 * Email-канал доставки уведомлений (PLAN.md §5 M4, §9): делегирует отправку
 * [NotificationDelivery] (Stub в dev / Smtp при `app.email.provider=smtp`).
 *
 * Получателю нужен [NotificationRecipient.email]; если email отсутствует — [SendResult.Error]
 * (sender ретраит; при исчерпании — терминальный ERROR, fallback не требуется: это и так Email).
 */
@Component
class EmailNotificationChannel(
    private val delivery: NotificationDelivery,
) : NotificationChannel {

    override val channelType: NotificationChannelType = NotificationChannelType.EMAIL

    override fun send(recipient: NotificationRecipient, content: NotificationContent): SendResult {
        val to = recipient.email
        if (to.isNullOrBlank()) {
            return SendResult.Error("У получателя (${recipient.displayName}) нет email — Email-канал невозможен")
        }
        return delivery.send(to, content)
    }
}
