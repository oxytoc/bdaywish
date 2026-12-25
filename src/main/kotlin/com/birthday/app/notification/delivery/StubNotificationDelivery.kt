package com.birthday.app.notification.delivery

import com.birthday.app.notification.NotificationContent
import com.birthday.app.notification.SendResult
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/**
 * Dev-заглушка email-доставки уведомлений (`app.email.provider=stub`, дефолт — PLAN.md §5 M4).
 * Логирует тип/тему уведомления и **маскированный** email (PLAN §7: маскирование ПДн в логах).
 *
 * **Под prod-профилем НЕ логирует полные токены** из ссылок (чек-лист M4): ссылка `/wish/{token}`
 * содержит magic_token, поэтому под `prod` логируется только тип + маскированный email, а полная
 * ссылка — нет. В dev (`!prod`) ссылка логируется целиком — по ней можно вручную пройти вишлист-форму
 * (тот же паттерн, что у [com.birthday.app.user.service.LoggingEmailSender]).
 *
 * Активен только при `provider=stub` (или свойство отсутствует); при `provider=smtp` работает
 * [SmtpNotificationDelivery] (взаимное исключение через `@ConditionalOnProperty`).
 */
@Component
@ConditionalOnProperty(name = ["app.email.provider"], havingValue = "stub", matchIfMissing = true)
class StubNotificationDelivery(
    private val environment: Environment,
) : NotificationDelivery {

    private val log = LoggerFactory.getLogger(StubNotificationDelivery::class.java)

    override fun send(to: String, content: NotificationContent): SendResult {
        val masked = maskEmail(to)
        if (environment.activeProfiles.contains("prod")) {
            // prod: не логируем полную ссылку (magic_token) — только тип/тему + маскированный email.
            log.info("EMAIL (stub, prod): уведомление '{}' для {} НЕ отправлено (полные токены не логируются)", content.subject ?: "notification", masked)
        } else {
            // dev: логируем ссылку целиком — по ней можно вручную пройти вишлист-форму.
            log.info(
                "EMAIL (stub): '{}' → {} | текст: {} | ссылка: {}",
                content.subject ?: "notification", masked, content.text, content.link ?: "(без ссылки)",
            )
        }
        return SendResult.Success("stub")
    }

    /** Маскирование email (PLAN §7): `ivan@example.com` → `i***@example.com` (паттерн LoggingEmailSender). */
    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return "***"
        return email.substring(0, 1) + "***" + email.substring(at)
    }
}
