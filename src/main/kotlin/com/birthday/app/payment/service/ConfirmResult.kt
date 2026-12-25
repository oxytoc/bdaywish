package com.birthday.app.payment.service

/**
 * Результат подтверждения взноса treasurer'ом / ADMIN'ом команды (POST .../collections/{id}/confirm):
 * - [CONFIRMED] — SENT → CONFIRMED (+ `confirmed_at`, `confirmed_by_member_id`);
 * - [ALREADY_CONFIRMED] — повторный confirm: no-op с сообщением (§5 M5; статус не меняется);
 * - [NOT_SENT_YET] — взнос ещё PENDING: подтверждать нечего (платёж не отмечен) — сообщение об ошибке.
 * - [STATUS_CONFLICT] — статус изменился между чтением и точечным conditional UPDATE
 *   ([ContributionRepository.confirmIfSent] вернул 0 при статусе SENT): параллельная мутация
 *   менеджера (MINOR-2 ревью M5) — «Статус уже изменился, обновите страницу».
 */
enum class ConfirmResult {
    CONFIRMED,
    ALREADY_CONFIRMED,
    NOT_SENT_YET,
    STATUS_CONFLICT,
}