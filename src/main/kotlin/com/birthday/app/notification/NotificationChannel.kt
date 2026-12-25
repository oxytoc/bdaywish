package com.birthday.app.notification

import com.birthday.app.notification.model.NotificationChannelType

/**
 * Канал доставки уведомлений (PLAN.md §5 M4, §8–9). Интерфейс-абстракция над конкретным
 * транспортом (Email/VK): [send] возвращает [SendResult] (успех | ошибка с сообщением).
 *
 * Реализации: [EmailNotificationChannel] (через [com.birthday.app.notification.delivery.NotificationDelivery])
 * и [VkNotificationChannel] (через [com.birthday.app.notification.vk.VkApi]). Выбор канала на
 * member'а делает [NotificationDispatcher] (VK, если `vk_user_id != null && vk_messages_allowed`,
 * иначе Email). Вебхук-канал НЕ реализуем (отложен, §13).
 */
interface NotificationChannel {

    /** Тип канала, который этот [NotificationChannel] реализует (для маппинга channel→impl в sender'е). */
    val channelType: NotificationChannelType

    /**
     * Отправляет [content] получателю [recipient].
     *
     * @return [SendResult.Success] при доставке; [SendResult.Error] с причиной при неудаче
     *         (_sender ретраит с backoff, на VK — fallback на Email после max-attempts, §8)._
     */
    fun send(recipient: NotificationRecipient, content: NotificationContent): SendResult
}
