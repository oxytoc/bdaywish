package com.birthday.app.user.service

import com.birthday.app.admin.service.IntegrationSettingsService
import com.birthday.app.notification.SendResult
import com.birthday.app.notification.delivery.SmtpTransport
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component

/**
 * «Молчащий» EmailSender для профиля `prod` при `app.email.provider=stub` (дефолт): НЕ логирует
 * ссылки и токены — [LoggingEmailSender] под prod мог бы утекать сырыми токенами в логи.
 *
 * Заменён реальным SMTP-sender'ом при `provider=smtp` ([SmtpEmailSender], PLAN §5 M4, §9):
 * бины EmailSender взаимно исключаются через `@ConditionalOnProperty`. Активен под `prod`
 * И при `provider=stub` (или свойстве отсутствует); при `provider=smtp` работает [SmtpEmailSender].
 *
 * **Переопределение через БД:** если админ-панелью провайдер переключён на `smtp`
 * ([IntegrationSettingsService.email] — БД-настройки перекрывают env), бин реально отправляет
 * письмо через [SmtpTransport] по эффективным настройкам (prod-деплой с настройками из БД —
 * штатный сценарий: env-свойство остаётся `stub`, реальная отправка включается настройкой).
 * Отказ SMTP не роняет бизнес-операцию (fire-and-forget).
 */
@Component
@Profile("prod")
@ConditionalOnProperty(name = ["app.email.provider"], havingValue = "stub", matchIfMissing = true)
class NoOpEmailSender(
    private val settingsService: IntegrationSettingsService,
    private val smtpTransport: SmtpTransport,
    @Value("\${spring.mail.username:}") private val mailUsername: String,
) : EmailSender {

    private val log = LoggerFactory.getLogger(NoOpEmailSender::class.java)

    override fun sendVerification(email: String, link: String) {
        if (!sendViaSmtpIfConfigured(email, AuthEmailMessages.VERIFICATION_SUBJECT, AuthEmailMessages.VERIFICATION_INTRO, link)) {
            // Без email/ссылки в логе: под prod сырые токены и ПДн не логируем.
            log.warn("EMAIL (prod, заглушка до M4): письмо верификации НЕ отправлено — настройте SMTP (PLAN §9)")
        }
    }

    override fun sendPasswordReset(email: String, link: String) {
        if (!sendViaSmtpIfConfigured(email, AuthEmailMessages.PASSWORD_RESET_SUBJECT, AuthEmailMessages.PASSWORD_RESET_INTRO, link)) {
            log.warn("EMAIL (prod, заглушка до M4): письмо сброса пароля НЕ отправлено — настройте SMTP (PLAN §9)")
        }
    }

    override fun sendMemberInvite(email: String, link: String) {
        if (!sendViaSmtpIfConfigured(email, AuthEmailMessages.MEMBER_INVITE_SUBJECT, AuthEmailMessages.MEMBER_INVITE_INTRO, link)) {
            log.warn("EMAIL (prod, заглушка до M4): инвайт коллеги НЕ отправлен — настройте SMTP (PLAN §9)")
        }
    }

    /**
     * При эффективном провайдере `smtp` — реальная отправка (темы/текст — [AuthEmailMessages]);
     * `true` — письмо ушло через SMTP, `false` — провайдер не smtp (вызывающий логирует заглушку).
     */
    private fun sendViaSmtpIfConfigured(email: String, subject: String, intro: String, link: String): Boolean {
        val eff = settingsService.email()
        if (eff.provider != IntegrationSettingsService.PROVIDER_SMTP) return false
        // Эффективные настройки уже разрешены — прокидываем в транспорт (один резолв на письмо).
        val result = smtpTransport.sendRaw(email, subject, AuthEmailMessages.body(intro, link), mailUsername, eff)
        if (result is SendResult.Error) {
            log.error("SMTP: не удалось отправить письмо '{}' на {}: {}", subject, maskEmail(email), result.message)
        }
        return true
    }

    /** Оставляет первую букву и домен: `ivan@example.com` → `i***@example.com`. */
    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return "***"
        return email.substring(0, 1) + "***" + email.substring(at)
    }
}
