package com.birthday.app.user

import com.birthday.app.config.EmailProperties
import com.birthday.app.user.service.SmtpEmailSender
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.springframework.mail.MailSendException
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender

/**
 * Юнит-тесты [SmtpEmailSender] (PLAN.md §5 M4, §9): формирование писем (верификация/сброс/инвайт)
 * через мок [JavaMailSender] — живая SMTP-проверка отложена до появления кредшелов (нет тестового
 * SMTP-сервера). Покрытие: состав письма (to/тема/текст со ссылкой), разрешение адреса отправителя
 * (app.email.from → fallback на spring.mail.username), и что отказ SMTP НЕ роняет бизнес-операцию
 * (fire-and-forget — регистрация не падает при недоступном SMTP; повтор — через resend-flow).
 *
 * Включение по свойству `app.email.provider` (взаимное исключение бинов) — в
 * [SmtpEmailSenderConfigTest] (@SpringBootTest с provider=smtp).
 */
class SmtpEmailSenderTest {

    private val javaMailSender = Mockito.mock(JavaMailSender::class.java)
    private val captor = ArgumentCaptor.forClass(SimpleMailMessage::class.java)

    private fun sender(from: String = "noreply@example.com", mailUsername: String = "mail-user") =
        SmtpEmailSender(javaMailSender, EmailProperties().apply { provider = "smtp"; this.from = from }, mailUsername)

    @Test
    fun `sendVerification — формирует письмо (to, тема, текст со ссылкой, from)`() {
        sender().sendVerification("user@example.com", "https://app/verify-email?token=abc")

        Mockito.verify(javaMailSender).send(captor.capture())
        val msg = captor.value
        assertThat(msg.to).containsExactly("user@example.com")
        assertThat(msg.subject).contains("подтверждение")
        assertThat(msg.text).contains("https://app/verify-email?token=abc")
        assertThat(msg.from).isEqualTo("noreply@example.com")
    }

    @Test
    fun `sendPasswordReset и sendMemberInvite — свои темы и ссылка`() {
        sender().sendPasswordReset("user@example.com", "https://app/reset-password?token=xyz")
        Mockito.verify(javaMailSender).send(captor.capture())
        assertThat(captor.value.subject).contains("сброс пароля")
        assertThat(captor.value.text).contains("https://app/reset-password?token=xyz")

        Mockito.reset(javaMailSender)
        sender().sendMemberInvite("user@example.com", "https://app/invite/tok")
        Mockito.verify(javaMailSender).send(captor.capture())
        assertThat(captor.value.subject).contains("приглашение")
        assertThat(captor.value.text).contains("https://app/invite/tok")
    }

    @Test
    fun `from пустой — fallback на spring mail username`() {
        sender(from = "", mailUsername = "fallback@mail.com").sendVerification("user@example.com", "https://link")

        Mockito.verify(javaMailSender).send(captor.capture())
        assertThat(captor.value.from).isEqualTo("fallback@mail.com")
    }

    @Test
    fun `отказ SMTP — не выбрасывает исключение (fire-and-forget, не роняет регистрацию)`() {
        Mockito.doThrow(MailSendException("smtp boom")).`when`(javaMailSender).send(Mockito.any(SimpleMailMessage::class.java))

        // Не должно падать: ошибка логируется и гасится (resend-flow позволяет повторить отправку).
        sender().sendVerification("user@example.com", "https://link")
    }
}
