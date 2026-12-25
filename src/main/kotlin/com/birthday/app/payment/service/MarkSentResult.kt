package com.birthday.app.payment.service

/**
 * Результат публичного «Я перевёл» (POST `/pay/{token}`, §5 M5, §13.10):
 * - [MARKED] — условный UPDATE выполнил переход PENDING → SENT (+ `sent_at`);
 * - [ALREADY_SENT] — взнос уже SENT: идемпотентный повтор БЕЗ изменения статуса/`sent_at`
 *   (гонка двух POST'ов или повторный клик — второй получает этот результат);
 * - [ALREADY_CONFIRMED] — взнос уже CONFIRMED: treasurer не должен «отменять» подтверждение
 *   через публичный `/pay` (§5 M5) — сообщение «уже подтверждено», кнопка неактивна.
 */
enum class MarkSentResult {
    MARKED,
    ALREADY_SENT,
    ALREADY_CONFIRMED,
}