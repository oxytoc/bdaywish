package com.birthday.app.notification.model

/**
 * Тип уведомления (колонка `type` VARCHAR в V7, PLAN.md §4.6). Хранится именем константы
 * (`@Enumerated(EnumType.STRING)`), так как `type` — обычный varchar, а не нативный PG enum.
 *
 * Ключ идемпотентности outbox'а — `(event_id, member_id, type, remind_no)`: одно и то же
 * [WISH_REQUEST] с одним `remind_no` не дублируется; серия напоминаний ([remindNo] 1..N) работает.
 *
 * В M4 реализован [WISH_REQUEST] (ссылка на вишлист-форму). В M5 реализованы [FUNDRAISING_START]
 * (первичное уведомление о старте сбора: сумма, реквизиты treasurer'а, `/pay/{token}`, §6 сценарий 3)
 * и [PAYMENT_REMINDER] (напоминание несдавшим с увеличенным `remind_no`, §5 M5) — контент
 * реконструируется [com.birthday.app.notification.NotificationContentBuilder].
 */
enum class NotificationType {
    /** Опрос именинника: ссылка `/wish/{magicToken}` на вишлист-форму (M4). */
    WISH_REQUEST,

    /** Первичное уведомление о старте сбора — сумма, реквизиты, `/pay/{token}` (M5, remind_no=0). */
    FUNDRAISING_START,

    /** Напоминание о неоплаченном взносе с увеличенным `remind_no` (M5, только плательщики PENDING). */
    PAYMENT_REMINDER,
}
