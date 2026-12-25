package com.birthday.app.birthday.service

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus

/**
 * Anti-spoiler путь (b) (PLAN.md §7, правило 2 AGENTS.md): залогиненный именинник не видит
 * своего АКТИВНОГО события (статус ≠ COMPLETED) — в списках, деталях и статусы взносов
 * (таблица сбора, PLAN.md §5 M5). Единый источник предиката — чтобы правило не разъезжалось:
 * [EventService] (`listEventsForUser` / `getEventDetail`) и
 * [com.birthday.app.payment.service.PaymentService] (`requireCollectionManager` — list/confirm/
 * changeAmount) используют именно его (MINOR-1 ревью M5: ADMIN-именинник по прямому URL не
 * должен обходить 403 detail-страницы через таблицу сбора).
 *
 * COMPLETED-событие видно имениннику (событие больше не «активно» — решение M3).
 */
object EventSpoilerGuard {

    /**
     * `true` если [memberId] — именинник события [event] и событие НЕ завершено
     * (статус ≠ COMPLETED). `memberId == null` (пользователь без member-записи) → `false`.
     */
    fun isOwnActiveEvent(event: BirthdayEvent, memberId: Long?): Boolean =
        memberId != null && event.birthdayMemberId == memberId &&
            event.status != BirthdayEventStatus.COMPLETED
}
