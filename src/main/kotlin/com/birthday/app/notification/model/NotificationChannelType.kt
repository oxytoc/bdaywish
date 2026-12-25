package com.birthday.app.notification.model

/**
 * Канал доставки уведомления — нативный PG enum `notification_channel` (V7, PLAN.md §4.6).
 * Метки ВЕРХНИМ регистром — как в pg_enum.
 *
 * MVP-каналы: Email и VK (вебхук отложен — решение §13). VK выбирается, если у коллеги
 * задан `vk_user_id` и дано разрешение на сообщения (`vk_messages_allowed`); иначе Email.
 * При исчерпании попыток VK — fallback-переписывание записи на Email (§8).
 */
enum class NotificationChannelType {
    EMAIL,
    VK,
}
