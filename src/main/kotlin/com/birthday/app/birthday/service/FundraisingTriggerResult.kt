package com.birthday.app.birthday.service

/**
 * Результат попытки событийного запуска сбора ([FundraisingTrigger.tryStartForEvent],
 * PLAN.md §5 M7.2, §13.21).
 *
 * - [STARTED] — переход WISH_* → FUNDRAISING выполнен В ЭТОМ вызове (взносы + outbox
 *   FUNDRAISING_START созданы в той же транзакции);
 * - [SKIPPED_NO_TREASURER] — treasurer не назначен (§4.4): событие остаётся в WISH_* и ждёт
 *   назначения (крон логирует причину; событийный вызов — молча);
 * - [SKIPPED_NOT_IN_WINDOW] — окно сбора ещё не наступило (`daysUntil >
 *   start_fundraising_days_before` в TZ команды) либо `event_date` уже прошёл (прошедшие
 *   события завершает cron, M6): событие дождётся крона;
 * - [SKIPPED_WRONG_STATUS] — статус ∉ {WISH_REQUESTED, WISH_RECEIVED} (сбор уже запущен /
 *   параллельная смена статуса) — no-op (идемпотентность);
 * - [SKIPPED_NOT_PERSISTED] — workspace, событие или его id отсутствует (defensive no-op):
 *   запускать сбор не по чему, событие дождётся следующего крон-прогона.
 */
enum class FundraisingTriggerResult {
    STARTED,
    SKIPPED_NO_TREASURER,
    SKIPPED_NOT_IN_WINDOW,
    SKIPPED_WRONG_STATUS,
    SKIPPED_NOT_PERSISTED,
}
