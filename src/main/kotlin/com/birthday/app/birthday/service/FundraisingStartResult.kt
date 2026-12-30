package com.birthday.app.birthday.service

/**
 * Результат внутреннего запуска сбора WISH_REQUESTED/WISH_RECEIVED → FUNDRAISING
 *: переход требует treasurer'а (`treasurer_member_id != null`).
 *
 * - [STARTED] — переход выполнен (wish_type при необходимости → MONEY);
 * - [SKIPPED_NO_TREASURER] — treasurer не назначен: переход НЕ выполнен (событие остаётся
 * в WISH_*), причина кроном логируется (skip + log, НЕ исключение, чтобы не ронять обработку остальных событий/команд); админ видит предупреждение в UI события и списка.
 */
enum class FundraisingStartResult {
    STARTED,
    SKIPPED_NO_TREASURER,
}