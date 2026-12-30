package com.birthday.app.payment.dto

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull

/**
 * Форма изменения суммы взноса: редактируют только **ADMIN
 * команды** и **treasurer ЭТОГО сбора** — права проверяет
 * [com.birthday.app.payment.service.PaymentService.changeAmount]; MEMBER → 403.
 *
 * Валидация суммы: `1..MAX_AMOUNT` (₽) — на бэкенде (правило AGENTS.md «валидировать все входные
 * данные»), дублируется сервисным `require(amount > 0)` (защита от прямого вызова сервиса мимо
 * формы). Audit изменения — `contributions.updated_at`.
 */
data class AmountForm(

    @field:NotNull(message = "Укажите сумму")
    @field:Min(value = 1, message = "Сумма должна быть больше нуля")
    @field:Max(value = MAX_AMOUNT, message = "Сумма не больше $MAX_AMOUNT ₽")
    var amount: Int? = null,
) {
    companion object {
        // Long — тип value у @Min/@Max (jakarta.validation).
        const val MAX_AMOUNT: Long = 1_000_000
    }
}