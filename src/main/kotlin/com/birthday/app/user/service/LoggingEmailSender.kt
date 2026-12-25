package com.birthday.app.user.service

import org.slf4j.LoggerFactory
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
 */
@Component
@Profile("!prod")
@ConditionalOnProperty(name = ["app.email.provider"], havingValue = "stub", matchIfMissing = true)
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
