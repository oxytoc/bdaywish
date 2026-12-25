package com.birthday.app.birthday.service

/**
 * Результат внутреннего запуска сбора WISH_REQUESTED/WISH_RECEIVED → FUNDRAISING
 * (PLAN.md §4.4, §5 M5): переход требует treasurer'а (`treasurer_member_id != null`).
 *
 * - [STARTED] — переход выполнен (wish_type при необходимости → MONEY, §13.2);
 * - [SKIPPED_NO_TREASURER] — treasurer не назначен: переход НЕ выполнен (событие остаётся
 *   в WISH_*), причина кроном логируется (skip + log — НЕ исключение, чтобы не ронять обработку
 *   остальных событий/команд, §5 M5); админ видит предупреждение в UI события и списка.
 */
enum class FundraisingStartResult {
    STARTED,
    SKIPPED_NO_TREASURER,
}