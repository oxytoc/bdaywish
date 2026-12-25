package com.birthday.app.payment.dto

import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.tenant.model.PaymentMethodType
import java.time.LocalDate

/**
 * Данные публичной страницы взноса `/pay/{payment_token}` (PLAN.md §5 M5, §6 сценарий 3) —
 * БЕЗ логина (решение §13.10).
 *
 * **Anti-spoiler для `/pay`** (§5 M5): DTO содержит ТОЛЬКО данные ЭТОГО плательщика — имя
 * именинника, дату, сумму, эффективные реквизиты treasurer'а и СТАТУС СВОЕГО взноса. Статусы
 * других плательщиков, treasurer-личные данные и настройки workspace структурно не попадут
 * в модель страницы (гарантия DTO, паттерн [com.birthday.app.birthday.dto.WishPageData]).
 *
 * Возвращается [com.birthday.app.payment.service.PaymentService.getPayPageData]; невалидный
 * токен → `InvalidPayTokenException` (исключение, а не DTO).
 */
data class PayPageData(
    val birthdayMemberName: String,
    val eventDate: LocalDate,
    /** Сумма взноса (₽) — может быть изменена treasurer'ом/ADMIN'ом (§13.7). */
    val amount: Int,
    /** Эффективный способ сбора: override сбора, иначе реквизиты workspace. */
    val method: PaymentMethodType,
    val account: String?,
    val bank: String?,
    /** Статус ЭТОГО взноса (PENDING/SENT/CONFIRMED). */
    val status: PaymentStatus,
    /** Кнопка «Я перевёл» активна только для PENDING (одноразовость токена, §13.10). */
    val canMarkSent: Boolean,
)