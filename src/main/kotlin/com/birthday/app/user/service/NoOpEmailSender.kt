package com.birthday.app.user.service

import org.slf4j.LoggerFactory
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
 */
@Component
@Profile("prod")
@ConditionalOnProperty(name = ["app.email.provider"], havingValue = "stub", matchIfMissing = true)
class NoOpEmailSender : EmailSender {

    private val log = LoggerFactory.getLogger(NoOpEmailSender::class.java)

    override fun sendVerification(email: String, link: String) {
        // Без email/ссылки в логе: под prod сырые токены и ПДн не логируем.
        log.warn("EMAIL (prod, заглушка до M4): письмо верификации НЕ отправлено — настройте SMTP (PLAN §9)")
    }

    override fun sendPasswordReset(email: String, link: String) {
        log.warn("EMAIL (prod, заглушка до M4): письмо сброса пароля НЕ отправлено — настройте SMTP (PLAN §9)")
    }

    override fun sendMemberInvite(email: String, link: String) {
        log.warn("EMAIL (prod, заглушка до M4): инвайт коллеги НЕ отправлен — настройте SMTP (PLAN §9)")
    }
}