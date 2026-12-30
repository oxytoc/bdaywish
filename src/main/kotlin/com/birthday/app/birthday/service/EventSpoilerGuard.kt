package com.birthday.app.birthday.service

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus

/**
 * Anti-spoiler путь (b) (правило 2 AGENTS.md): залогиненный именинник не видит
 * своего АКТИВНОГО события (статус ≠ COMPLETED) — в списках, деталях и статусы взносов
 * (таблица сбора). Единый источник предиката — чтобы правило не разъезжалось:
 * [EventService] (`listEventsForUser` / `getEventDetail`) и
 * [com.birthday.app.payment.service.PaymentService] (`requireCollectionManager` — list/confirm/
 * changeAmount) используют именно его (ADMIN-именинник по прямому URL не должен обходить 403 detail-страницы через таблицу сбора).
 *
 * COMPLETED-событие видно имениннику (событие больше не «активно»).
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
