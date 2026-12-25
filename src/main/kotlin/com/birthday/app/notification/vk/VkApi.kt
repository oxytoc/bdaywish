package com.birthday.app.notification.vk

import com.birthday.app.notification.SendResult

/**
 * Транспорт VK-уведомлений (PLAN.md §5 M4, §8 — интеграция через единое сообщество сервиса).
 * Абстракция над `messages.send`, отделяющая [com.birthday.app.notification.VkNotificationChannel]
 * от конкретного VK API.
 *
 * Реализации:
 * - [StubVkApi] — dev-дефолт (пустой `vk.community-token`): логирует отправку, не шлёт реально.
 * - [RealVkApi] — реальная отправка (непустой `vk.community-token`) через `messages.send`.
 *
 * Выбор реализации — через [VkTokenPresentCondition]/[VkTokenAbsentCondition] (взаимное
 * исключение по непустоте токена сообщества). Ошибка VK (пользователь не разрешил сообщения,
 * API-ошибка) → [SendResult.Error]; sender после max-attempts на VK-канале выполняет
 * fallback-переписывание на Email (§8).
 */
interface VkApi {

    /**
     * Отправляет сообщение [message] пользователю VK с id [vkUserId] от лица сообщества.
     *
     * @return [SendResult.Success] при доставке; [SendResult.Error] с причиной при неудаче.
     */
    fun send(vkUserId: Long, message: String): SendResult
}
