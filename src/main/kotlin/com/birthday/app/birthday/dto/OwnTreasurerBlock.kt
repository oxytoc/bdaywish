package com.birthday.app.birthday.dto

import com.birthday.app.colleague.dto.MemberOption
import java.time.LocalDate

/**
 * Нейтральные данные блока «Ваш день рождения: назначьте ответственного за сбор»
 * (PLAN.md §5 M7.1, §13.14: **управление ≠ просмотр**) для ADMIN-именинника — рендерится
 * в списке событий (`events/list.html`) и на дашборде (`dashboard.html`).
 *
 * View-DTO намеренно БЕЗ статуса события, вишлиста и сумм сбора: блок показывается там, где
 * своё активное событие иначе скрыто от именинника (anti-spoiler путь (b), §7), и не должен
 * раскрывать детали сбора — только факт события и дату (именинник и так знает свой ДР;
 * спойлер — детали сбора). Кандидаты treasurer'а — члены workspace БЕЗ именинника.
 *
 * Строится [com.birthday.app.birthday.service.EventService.getOwnTreasurerBlock]; назначение
 * выполняется POST `/workspaces/{id}/events/{eid}/treasurer` (только ADMIN,
 * [com.birthday.app.birthday.service.EventService.assignTreasurer]).
 */
data class OwnTreasurerBlock(
    val eventId: Long,
    val eventDate: LocalDate,
    /** Факт уже назначенного treasurer'а — для корректной формулировки UI, без имени кандидата. */
    val treasurerAssigned: Boolean,
    /** Кандидаты treasurer'а — члены workspace, исключая именинника события. */
    val candidates: List<MemberOption>,
)