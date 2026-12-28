package com.birthday.app.payment.service

/**
 * Результат внеочередного «Напомнить» treasurer'ом / ADMIN'ом из таблицы сбора
 * (PLAN.md §5 M7.5, §0.2 п.6):
 * - [REMINDED] — `PAYMENT_REMINDER` поставлен в outbox плательщику
 *   (`remind_no = 1 + число существующих PAYMENT_REMINDER пары (event, payer)` — та же
 *   формула серии, что у крона; дедуп одного номера обеспечивает уникат V7
 *   `(event, member, type, remind_no)` — параллельный клик с тем же номером no-op);
 * - [DUPLICATE] — напоминание НЕ поставлено: первый `remind_no` серии был занят (гонка с кроном
 *   или повторным кликом между `count` и `enqueue`), повтор со сдвинутым номером (`remind_no+1`)
 *   тоже занят — честный результат вместо ложного REMINDED; дублей в outbox нет (MINOR-1 ревью M7.5);
 * - [NOT_PENDING] — взнос уже SENT/CONFIRMED: напоминать нечего (сообщение на таблице).
 */
enum class RemindResult {
    REMINDED,
    DUPLICATE,
    NOT_PENDING,
}