package com.birthday.app.notification

/**
 * Получатель уведомления — набор контактов из [com.birthday.app.tenant.model.WorkspaceMember],
 * необходимый каналам доставки.
 *
 * Email-канал использует [email]; VK-канал — [vkUserId]. [displayName] подставляется в текст
 * (приветствие) и в маскировку при логировании заглушками. Поля nullable: email у member'а
 * опционален в схеме (хотя на практике задаётся), vk_user_id — до подключения VK.
 */
data class NotificationRecipient(
    val email: String?,
    val vkUserId: Long?,
    val displayName: String,
)
