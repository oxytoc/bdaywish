package com.birthday.app.notification.delivery

import com.birthday.app.admin.service.IntegrationSettingsService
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
 *
 * **Переопределение через БД (обе стороны):** если в админ-панели провайдер переключён на
 * `smtp` ([IntegrationSettingsService.email] — БД-настройки перекрывают env), бин НЕ логирует,
 * а реально отправляет через [SmtpTransport] по эффективным настройкам — настройка вступает
 * в силу без рестарта (выбор бина по env-свойству при этом сохраняется: ровно один
 * [NotificationDelivery] в контексте). Обратное направление (env=smtp → БД=stub) обрабатывает
 * [SmtpNotificationDelivery]: гейт провайдера в [SmtpTransport] подавляет реальную отправку.
 */
@Component
@ConditionalOnProperty(name = ["app.email.provider"], havingValue = "stub", matchIfMissing = true)
class StubNotificationDelivery(
    private val environment: Environment,
    private val settingsService: IntegrationSettingsService,
    private val smtpTransport: SmtpTransport,
) : NotificationDelivery {

    private val log = LoggerFactory.getLogger(StubNotificationDelivery::class.java)

    override fun send(to: String, content: NotificationContent): SendResult {
        val eff = settingsService.email()
        if (eff.provider == IntegrationSettingsService.PROVIDER_SMTP) {
            // Эффективные настройки уже разрешены — прокидываем в транспорт (один резолв на отправку).
            return smtpTransport.sendContent(to, content, eff)
        }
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
