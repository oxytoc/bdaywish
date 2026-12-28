package com.birthday.app.birthday.dto

import com.birthday.app.birthday.model.WishType
import jakarta.validation.constraints.NotNull

/**
 * Форма публичной вишлист-страницы `/wish/{token}` (PLAN.md §5 M3, §6 сценарий 2):
 * выбор `wish_type` (radio GIFT/MONEY) + `wish_text` (описание подарка или ссылка).
 *
 * Решение M3: на форме доступны ТОЛЬКО GIFT и MONEY — NONE = «нет ответа» проставляется
 * логикой крона в M4 (§13.2), а не человеком; контроллер отклоняет NONE.
 * `wish_text` обязателен при GIFT, опционален при MONEY — проверка в сервисе
 * ([com.birthday.app.birthday.service.WishTextRequiredException]) и контроллере.
 *
 * Отправка — HTMX (`hx-post` на тот же путь; CSRF через meta-скрипт layouts/base.html,
 * правило 3 AGENTS.md); сервер отвечает фрагментом `public/wish :: content` (hx-swap outerHTML).
 */
data class WishForm(

    @field:NotNull(message = "Выберите вариант пожелания")
    var wishType: WishType? = null,

    var wishText: String? = null,
)