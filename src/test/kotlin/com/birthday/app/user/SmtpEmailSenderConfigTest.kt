package com.birthday.app.user

import com.birthday.app.user.service.EmailSender
import com.birthday.app.user.service.LoggingEmailSender
import com.birthday.app.user.service.NoOpEmailSender
import com.birthday.app.user.service.SmtpEmailSender
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.test.context.TestPropertySource
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * Тест включения email-провайдера по свойству `app.email.provider=smtp` (PLAN.md §5 M4, §9):
 * при `smtp` активен [SmtpEmailSender] (реальная отправка), а [LoggingEmailSender]/[NoOpEmailSender]
 * (stub-заглушки) ОТКЛЮЧены — @ConditionalOnProperty даёт взаимное исключение (ровно один
 * [EmailSender] в контексте). Это защищает от NoUniqueBeanDefinitionException при смене провайдера.
 *
 * [JavaMailSender] подменён моком (@TestConfiguration), чтобы контекст стартовал без реального SMTP;
 * живая SMTP-проверка отложена до появления кредшелов.
 */
@SpringBootTest
@TestPropertySource(properties = ["app.email.provider=smtp"])
@Testcontainers
class SmtpEmailSenderConfigTest {

    @Autowired private lateinit var applicationContext: ApplicationContext

    @TestConfiguration
    class MailConfig {
        @Bean
        fun mailSender(): JavaMailSender = Mockito.mock(JavaMailSender::class.java)
    }

    @Test
    fun `provider=smtp — SmtpEmailSender present, Logging и NoOp absent, ровно один EmailSender`() {
        assertThat(applicationContext.getBean(SmtpEmailSender::class.java)).isNotNull()
        assertThat(applicationContext.getBeanNamesForType(LoggingEmailSender::class.java)).isEmpty()
        assertThat(applicationContext.getBeanNamesForType(NoOpEmailSender::class.java)).isEmpty()
        assertThat(applicationContext.getBeanNamesForType(EmailSender::class.java)).hasSize(1)
    }

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
