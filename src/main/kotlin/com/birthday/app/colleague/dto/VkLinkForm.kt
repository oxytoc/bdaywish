package com.birthday.app.colleague.dto

import jakarta.validation.constraints.Positive

/**
 * Форма «Подключить VK» в профиле (PLAN.md §5 M2, §8, §13.3 — общее сообщество сервиса).
 *
 * VK-стаб: **в проде это будет VK ID OAuth + разрешение сообщений боту (M4)** — сейчас
 * коллега вручную вводит свой числовой VK ID и ставит галочку «разрешаю сообщения от
 * сообщества сервиса» (`vk_messages_allowed`). Пока `vkMessagesAllowed=false`, VK-канал
 * не используется — fallback на Email (§8).
 */
data class VkLinkForm(

    /** VK ID (стаб до M4: вручную, вместо OAuth). Опционально; если задан — положительный. */
    @field:Positive(message = "VK ID должен быть положительным числом")
    var vkUserId: Long? = null,

    /** Разрешение на сообщения от сообщества сервиса (VK-стаб; в проде — разрешение боту, M4). */
    var vkMessagesAllowed: Boolean = false,
)
