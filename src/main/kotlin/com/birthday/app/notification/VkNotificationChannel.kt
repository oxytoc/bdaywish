package com.birthday.app.notification

import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.vk.VkApi
import org.springframework.stereotype.Component

/**
 * VK-канал доставки уведомлений (PLAN.md §5 M4, §8): делегирует отправку [VkApi]
 * (Stub в dev / RealVkApi при непустом `vk.community-token`).
 *
 * Получателю нужен [NotificationRecipient.vkUserId]; если VK не подключён — [SendResult.Error].
 * VK не имеет отдельного поля темы, поэтому [NotificationContent.text] + [NotificationContent.link]
 * склеиваются в одно сообщение (ссылка вишлист-формы — в теле сообщения).
 *
 * Ошибка VK (пользователь не разрешил сообщения, API-ошибка) → [SendResult.Error]; sender после
 * max-attempts на VK-канале выполняет fallback-переписывание записи на Email (§8).
 */
@Component
class VkNotificationChannel(
    private val vkApi: VkApi,
) : NotificationChannel {

    override val channelType: NotificationChannelType = NotificationChannelType.VK

    override fun send(recipient: NotificationRecipient, content: NotificationContent): SendResult {
        val vkUserId = recipient.vkUserId
        if (vkUserId == null) {
            return SendResult.Error("У получателя (${recipient.displayName}) не подключён VK — VK-канал невозможен")
        }
        val message = buildString {
            append(content.text)
            if (!content.link.isNullOrBlank()) {
                append("\n\n")
                append(content.link)
            }
        }
        return vkApi.send(vkUserId, message)
    }
}
