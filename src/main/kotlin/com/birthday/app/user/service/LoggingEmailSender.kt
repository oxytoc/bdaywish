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
 * Заглушка EmailSender для dev-профиля (`app.email.provider=stub`, дефолт) — логирует ссылку
 * вместо реальной отправки. Заменена реальным SMTP-sender'ом при `provider=smtp`
 * ([SmtpEmailSender], PLAN §5 M4, §9): бины взаимно исключаются через `@ConditionalOnProperty`
 * (ровно один [EmailSender] в контексте при любом значении провайдера).
 *
 * Email маскируется (PLAN §7: маскирование ПДн в логах); ссылка нужна для отладки —
 * в dev-режиме по ней можно пройти верификацию/сброс вручную.
 *
 * Активен только вне профиля `prod` И при `provider=stub` (или свойстве отсутствует);
 * под `prod` при `provider=stub` работает [NoOpEmailSender] (НЕ логирует сырые токены).
 *
 * **Переопределение через БД:** если админ-панелью провайдер переключён на `smtp`
 * ([IntegrationSettingsService.email] — БД-настройки перекрывают env), бин реально отправляет
 * письмо через [SmtpTransport] по эффективным настройкам (темы/текст — [AuthEmailMessages],
 * как у [SmtpEmailSender]); отказ SMTP не роняет бизнес-операцию (fire-and-forget). Заглушечный
 * лог при этом НЕ пишется (письмо реально ушло, а не «заглушка»).
 */
@Component
@Profile("!prod")
@ConditionalOnProperty(name = ["app.email.provider"], havingValue = "stub", matchIfMissing = true)
class LoggingEmailSender(
    private val settingsService: IntegrationSettingsService,
    private val smtpTransport: SmtpTransport,
    @Value("\${spring.mail.username:}") private val mailUsername: String,
) : EmailSender {

    private val log = LoggerFactory.getLogger(LoggingEmailSender::class.java)

    override fun sendVerification(email: String, link: String) {
        if (!sendViaSmtpIfConfigured(email, AuthEmailMessages.VERIFICATION_SUBJECT, AuthEmailMessages.VERIFICATION_INTRO, link)) {
            log.info("EMAIL (заглушка, до M4): подтверждение адреса {} → {}", maskEmail(email), link)
        }
    }

    override fun sendPasswordReset(email: String, link: String) {
        if (!sendViaSmtpIfConfigured(email, AuthEmailMessages.PASSWORD_RESET_SUBJECT, AuthEmailMessages.PASSWORD_RESET_INTRO, link)) {
            log.info("EMAIL (заглушка, до M4): сброс пароля {} → {}", maskEmail(email), link)
        }
    }

    override fun sendMemberInvite(email: String, link: String) {
        if (!sendViaSmtpIfConfigured(email, AuthEmailMessages.MEMBER_INVITE_SUBJECT, AuthEmailMessages.MEMBER_INVITE_INTRO, link)) {
            log.info("EMAIL (заглушка, до M4): инвайт коллеги {} → {}", maskEmail(email), link)
        }
    }

    /**
     * При эффективном провайдере `smtp` — реальная отправка (темы/текст — [AuthEmailMessages]);
     * `true` — письмо ушло через SMTP (заглушечный лог не нужен), `false` — провайдер не smtp
     * (вызывающий логирует заглушку). Отказ SMTP не роняет бизнес-операцию.
     */
    private fun sendViaSmtpIfConfigured(email: String, subject: String, intro: String, link: String): Boolean {
        val eff = settingsService.email()
        if (eff.provider != IntegrationSettingsService.PROVIDER_SMTP) return false
        // Эффективные настройки уже разрешены — прокидываем в транспорт (один резолв на письмо).
        val result = smtpTransport.sendRaw(email, subject, AuthEmailMessages.body(intro, link), mailUsername, eff)
        if (result is SendResult.Error) {
            // Отказ SMTP не роняет бизнес-операцию (полный контент/токены не логируем).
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
