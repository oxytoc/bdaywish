package com.birthday.app.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Свойства email-доставки (`app.email.*`, PLAN.md §5 M4, §9).
 *
 * - [provider] — `stub` (дефолт) или `smtp`. Определяет, какой бин [com.birthday.app.user.service.EmailSender]
 *   и какой [com.birthday.app.notification.delivery.NotificationDelivery] активны:
 *   - `stub` → [com.birthday.app.user.service.LoggingEmailSender] (!prod) /
 *     [com.birthday.app.user.service.NoOpEmailSender] (prod) + [com.birthday.app.notification.delivery.StubNotificationDelivery];
 *   - `smtp` → [com.birthday.app.user.service.SmtpEmailSender] +
 *     [com.birthday.app.notification.delivery.SmtpNotificationDelivery] (реальная отправка через `spring.mail.*`).
 *
 *   Бины взаимно исключаются через `@ConditionalOnProperty` (ровно один EmailSender/NotificationDelivery
 *   в контексте при любом значении).
 * - [from] — явный адрес отправителя (§9: «явный MAIL_FROM»); если пуст — берётся `spring.mail.username`.
 *
 * Дефолты дублируются в application.yml.
 */
@Component
@ConfigurationProperties(prefix = "app.email")
class EmailProperties {

    /** Провайдер email: `stub` (заглушка, дефолт) или `smtp` (реальная отправка). */
    var provider: String = "stub"

    /** Адрес отправителя (MAIL_FROM); пусто → spring.mail.username. */
    var from: String = ""
}
