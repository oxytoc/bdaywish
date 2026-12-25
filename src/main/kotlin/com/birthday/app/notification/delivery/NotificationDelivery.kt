package com.birthday.app.notification.delivery

import com.birthday.app.notification.NotificationContent
import com.birthday.app.notification.SendResult

/**
 * Транспорт email-уведомлений (PLAN.md §5 M4, §9). Абстракция над конкретной SMTP-отправкой,
 * отделяющая [com.birthday.app.notification.EmailNotificationChannel] от JavaMailSender.
 *
 * Реализации:
 * - [StubNotificationDelivery] — dev-дефолт (`app.email.provider=stub`): логирует тип/тему и
 *   маскированный email; под prod-профилем НЕ логирует полные токены из ссылок.
 * - [SmtpNotificationDelivery] — реальная отправка (`app.email.provider=smtp`) через JavaMailSender.
 *
 * Ошибка транспорта → [SendResult.Error] (sender ретраит с backoff). Исключения из [send]
 * НЕ выбрасываются наружу — канал превращает их в [SendResult.Error], чтобы цикл sender'а
 * не падал на одной сбойной доставке.
 */
interface NotificationDelivery {

    /**
     * Отправляет письмо на адрес [to] с контентом [content] (тема/текст/ссылка).
     *
     * @return [SendResult.Success] при доставке; [SendResult.Error] с причиной при неудаче.
     */
    fun send(to: String, content: NotificationContent): SendResult
}
