package com.birthday.app.user.service

import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component

/**
 * Заглушка EmailSender до M4 — заменить реальным SMTP-sender'ом (PLAN §9):
 * логирует ссылку вместо реальной отправки.
 *
 * Email маскируется (PLAN §7: маскирование ПДн в логах); ссылка нужна для отладки —
 * в dev-режиме по ней можно пройти верификацию/сброс вручную.
 *
 * Активен только вне профиля `prod` (M7): под `prod` работает [NoOpEmailSender],
 * который НЕ логирует сырые токены из ссылок.
 */
@Component
@Profile("!prod")
class LoggingEmailSender : EmailSender {

    private val log = LoggerFactory.getLogger(LoggingEmailSender::class.java)

    override fun sendVerification(email: String, link: String) {
        log.info("EMAIL (заглушка, до M4): подтверждение адреса {} → {}", maskEmail(email), link)
    }

    override fun sendPasswordReset(email: String, link: String) {
        log.info("EMAIL (заглушка, до M4): сброс пароля {} → {}", maskEmail(email), link)
    }

    override fun sendMemberInvite(email: String, link: String) {
        log.info("EMAIL (заглушка, до M4): инвайт коллеги {} → {}", maskEmail(email), link)
    }

    /** Оставляет первую букву и домен: `ivan@example.com` → `i***@example.com`. */
    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return "***"
        return email.substring(0, 1) + "***" + email.substring(at)
    }
}
