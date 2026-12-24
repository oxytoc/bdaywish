package com.birthday.app.user.service

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component

/**
 * «Молчащий» EmailSender для профиля `prod` (M7): НЕ логирует ссылки и токены —
 * [LoggingEmailSender] под prod мог бы утекать сырыми токенами в логи.
 *
 * Заглушка до M4 — заменить реальным SMTP-sender'ом (PLAN §9). Бин [EmailSender]
 * присутствует в контексте при ЛЮБОМ профиле ([LoggingEmailSender] — `!prod`,
 * этот — `prod`), приложение стартует в любом режиме.
 */
@Component
@Profile("prod")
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