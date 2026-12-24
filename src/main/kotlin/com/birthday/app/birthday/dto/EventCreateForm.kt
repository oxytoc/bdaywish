package com.birthday.app.birthday.dto

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull

/**
 * Форма создания события дня рождения (PLAN.md §5 M3): выбор коллеги из списка workspace
 * + год (дефолт — текущий). `event_date` считается из `birth_date` коллеги для выбранного года
 * (29 февраля → 28 февраля в невисокосный год — конвенция M3, примечание PLAN §4.4).
 *
 * Дубль `(member, event_date)` отклоняется сервисом ([com.birthday.app.birthday.service.BirthdayEventDuplicateException])
 * и контроллером (ошибка поля `year`); чужой member workspace → AccessDeniedException (403)
 * в сервисе (изоляция, правило 1 AGENTS.md).
 *
 * Возрастная граница ДР (~120 лет) проверяется при создании коллеги (M2) — здесь год события
 * ограничен рамками [MIN_YEAR]..[MAX_YEAR].
 */
data class EventCreateForm(

    @field:NotNull(message = "Выберите коллегу")
    var birthdayMemberId: Long? = null,

    @field:NotNull(message = "Укажите год")
    @field:Min(value = MIN_YEAR, message = "Год — не раньше $MIN_YEAR")
    @field:Max(value = MAX_YEAR, message = "Год — не позже $MAX_YEAR")
    var year: Int? = null,
) {
    companion object {
        // Long — тип value у @Min/@Max (jakarta.validation).
        const val MIN_YEAR: Long = 2000
        const val MAX_YEAR: Long = 2100
    }
}