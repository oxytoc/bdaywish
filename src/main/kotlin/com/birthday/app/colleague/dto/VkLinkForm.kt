package com.birthday.app.colleague.dto

import jakarta.validation.constraints.Positive

/**
 * Форма «Подключить VK» в профиле (общее сообщество сервиса).
 *
 * VK-стаб: **в проде это будет VK ID OAuth + разрешение сообщений боту ** — сейчас
 * коллега вручную вводит свой числовой VK ID и ставит галочку «разрешаю сообщения от
 * сообщества сервиса» (`vk_messages_allowed`). Пока `vkMessagesAllowed=false`, VK-канал
 * не используется — fallback на Email.
 */
data class VkLinkForm(

    /** VK ID (стаб: вручную, вместо OAuth). Опционально; если задан — положительный. */
    @field:Positive(message = "VK ID должен быть положительным числом")
    var vkUserId: Long? = null,

    /** Разрешение на сообщения от сообщества сервиса (VK-стаб, в проде, разрешение боту). */
    var vkMessagesAllowed: Boolean = false,
)
