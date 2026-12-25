package com.birthday.app.notification.model

/**
 * Тип уведомления (колонка `type` VARCHAR в V7, PLAN.md §4.6). Хранится именем константы
 * (`@Enumerated(EnumType.STRING)`), так как `type` — обычный varchar, а не нативный PG enum.
 *
 * Ключ идемпотентности outbox'а — `(event_id, member_id, type, remind_no)`: одно и то же
 * [WISH_REQUEST] с одним `remind_no` не дублируется; серия напоминаний ([remindNo] 1..N) работает.
 *
 * В M4 реализован [WISH_REQUEST] (ссылка на вишлист-форму). [FUNDRAISING_START] и
 * [PAYMENT_REMINDER] зарезервированы под M5 (сборы, §5 M5 / §6 сценарий 3) — здесь только
 * объявлены как тип-константы, чтобы outbox-схема и builders были готовы к подключению.
 */
enum class NotificationType {
    /** Опрос именинника: ссылка `/wish/{magicToken}` на вишлист-форму (M4). */
    WISH_REQUEST,

    /** Первичное уведомление о старте сбора — сумма, реквизиты, `/pay/{token}` (M5). */
    FUNDRAISING_START,

    /** Напоминание о неоплаченном взносе с увеличенным `remind_no` (M5). */
    PAYMENT_REMINDER,
}
