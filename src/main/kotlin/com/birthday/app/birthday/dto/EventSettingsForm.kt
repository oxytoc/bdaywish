package com.birthday.app.birthday.dto

import jakarta.validation.constraints.Size

/**
 * Форма настроек события (PLAN.md §5 M5, §3 п.3): treasurer сбора + кастомные реквизиты
 * (`custom_payment_details`, §4.4). Сохраняет только ADMIN workspace (проверка
 * [com.birthday.app.birthday.service.EventService.updateEventSettings]; чужой workspace → 403).
 *
 * Все поля опциональны:
 * - `treasurerMemberId` — null/пусто → treasurer не назначен («— не назначен —»; FUNDRAISING
 *   без treasurer'а крон НЕ запускает — §4.4, поведение M5); именинник события treasurer'ом
 *   быть не может (MINOR-1 ревью M5 — ошибка сервиса
 *   [com.birthday.app.birthday.service.BirthdayMemberTreasurerException]);
 * - реквизиты — per-field override Реквизитов workspace (§6 сценарий 1): пустые поля →
 *   fallback на реквизиты команды (см. `PaymentDetailsResolver`); длина — не более 200
 *   символов (MINOR-8 ревью M5, по образцу остальных форм).
 */
data class EventSettingsForm(
    var treasurerMemberId: Long? = null,
    /** "" / null — не задан; иначе "PHONE_SBP" | "CARD" (валидируется контроллером). */
    var paymentMethod: String? = null,

    @field:Size(max = 200, message = "Счёт — не длиннее 200 символов")
    var paymentAccount: String? = null,

    @field:Size(max = 200, message = "Банк — не длиннее 200 символов")
    var paymentBank: String? = null,
)