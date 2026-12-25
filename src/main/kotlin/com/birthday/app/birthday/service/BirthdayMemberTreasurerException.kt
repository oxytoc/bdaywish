package com.birthday.app.birthday.service

/**
 * Попытка назначить именинника treasurer'ом сбора своего события (MINOR-1 ревью M5,
 * PLAN.md §5 M5): именинник не участвует в сборе (взносы и `/pay`-ссылки на него не создаются —
 * anti-spoiler §7), подтверждать собственные взносы бессмысленно, а таблица сбора от него
 * скрыта ([EventSpoilerGuard]). Ошибка формы поля `treasurerMemberId` (не 403) —
 * [com.birthday.app.birthday.controller.EventController.saveSettings].
 */
class BirthdayMemberTreasurerException :
    RuntimeException(MESSAGE) {
    companion object {
        const val MESSAGE = "Именинник не может быть ответственным за сбор своего события"
    }
}
