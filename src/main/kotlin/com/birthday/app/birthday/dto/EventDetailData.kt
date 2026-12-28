package com.birthday.app.birthday.dto

import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.tenant.model.PaymentMethodType
import java.time.LocalDate

/**
 * Данные детальной страницы события `/workspaces/{id}/events/{eventId}` (PLAN.md §5 M5, §3 п.3):
 * информация о событии + treasurer + кастомные реквизиты сбора (`custom_payment_details`, §4.4)
 * для предзаполнения формы настроек. View-DTO — JPA-сущность в шаблон не «свечается».
 *
 * Строится [com.birthday.app.birthday.service.EventService.getEventDetail]: доступ — члену
 * workspace; **anti-spoiler путь (b)** (§7): залогиненный именинник НЕ видит детали своего
 * активного события (AccessDeniedException → 403, как и в списке). Реквизиты формы — из
 * `custom_payment_details` (per-field, пустые → fallback на реквизиты workspace делает
 * `PaymentDetailsResolver` при отображении/отправке).
 */
data class EventDetailData(
    val eventId: Long,
    val eventDate: LocalDate,
    /**
     * Id именинника события — для фильтрации кандидатов treasurer'а в форме настроек
     * (M7.1, PLAN §0.2 п.2: именинник не может быть ответственным за свой сбор — в select он
     * не попадает; подсказка — events/detail.html). Свой id именинник знает и так — утечки нет.
     */
    val birthdayMemberId: Long,
    val birthdayMemberName: String,
    val status: BirthdayEventStatus,
    val wishType: WishType?,
    val wishText: String?,
    /** Назначенный treasurer сбора (null — не назначен; FUNDRAISING без него не стартует, §4.4). */
    val treasurerMemberId: Long?,
    val treasurerName: String?,
    /** Кастомный способ сбора (null — используется реквизит workspace). */
    val customPaymentMethod: PaymentMethodType?,
    val customPaymentAccount: String?,
    val customPaymentBank: String?,
    /** Событие в FUNDRAISING/COMPLETED — есть таблица сбора (доступ — treasurer/ADMIN). */
    val hasCollections: Boolean,
)