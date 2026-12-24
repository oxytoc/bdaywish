package com.birthday.app.colleague.dto

import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.Size

/**
 * Форма активации коллеги по инвайту `/invite/{token}` (claim-flow, PLAN.md §5 M2, §13.1).
 *
 * Коллега **сам даёт согласие на обработку ПДн** ([consent], 152-ФЗ) — точка дачи согласия
 * (→ `users.consent_given_at`). Пароль — минимум 8 символов; байтовая длина (≤72 байта UTF-8,
 * лимит BCrypt) проверяется в контроллере (паттерн [com.birthday.app.user.controller.AuthController]).
 *
 * VK-стаб ([vkUserId]/[vkMessagesAllowed]): **в проде это будет VK ID OAuth + разрешение
 * сообщений боту единого сообщества сервиса (M4, PLAN §8/§13.3)** — сейчас коллега вручную
 * вводит свой числовой VK ID и ставит галочку «разрешаю сообщения от сообщества». Оба поля
 * опциональны; если `vkUserId` не задан, VK-канал не подключается.
 */
data class ClaimForm(

    @field:NotBlank(message = "Укажите пароль")
    @field:Size(min = 8, message = "Пароль должен быть не менее 8 символов")
    var password: String = "",

    @field:NotBlank(message = "Подтвердите пароль")
    var passwordConfirm: String = "",

    /** Опциональное поле — fullname для отображения в интерфейсе. */
    var fullName: String? = null,

    @field:AssertTrue(message = "Необходимо согласие на обработку ПДн")
    var consent: Boolean = false,

    /** VK ID (стаб до M4: вручную, вместо OAuth). Опционально; если задан — должен быть положительным. */
    @field:Positive(message = "VK ID должен быть положительным числом")
    var vkUserId: Long? = null,

    /** Разрешение на сообщения от сообщества сервиса (VK-стаб; в проде — разрешение боту, M4). */
    var vkMessagesAllowed: Boolean = false,
)
