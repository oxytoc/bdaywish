package com.birthday.app.user

import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.EmailSender
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.util.UUID

/**
 * E2E полный цикл register→verify (PLAN.md §5 M4 чек-лист: «Полный e2e register→verify»):
 * регистрация → перехват ссылки верификации in-memory тест-двойником [EmailSender] → GET
 * `/verify-email?token=...` → `email_verified=true`.
 *
 * Тест-двойник — @Primary-бин [RecordingEmailSender] (захватывает ссылку), БЕЗ @MockitoBean
 * (он капризничал, см. задачу). Real-SMTP e2e отложен до появления кредшелов (нет тестового
 * SMTP-сервера) — здесь проверяется полный цикл с двойником, транспорт SMTP покрыт юнит-тестом
 * [com.birthday.app.user.SmtpEmailSenderTest].
 *
 * Rate-limit регистрации поднят (@TestPropertySource), чтобы не мешал тестам класса.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = ["app.rate-limit.register-per-minute=1000"])
class RegisterVerifyE2ETest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var passwordEncoder: PasswordEncoder
    @Autowired private lateinit var recordingEmailSender: RecordingEmailSender

    @TestConfiguration
    class Config {
        @Bean @Primary fun recordingEmailSender(): RecordingEmailSender = RecordingEmailSender()
    }

    @BeforeEach
    fun cleanDb() {
        recordingEmailSender.verificationLinks.clear()
        userRepository.deleteAll()
    }

    @Test
    fun `e2e register → verify — регистрация шлёт письмо, ссылка верифицирует email`() {
        val email = "e2e-${UUID.randomUUID()}@example.com"

        // 1. Регистрация → redirect на логин + письмо верификации захвачено двойником.
        mockMvc.perform(
            post("/register").with(csrf())
                .param("email", email)
                .param("password", PASSWORD)
                .param("passwordConfirm", PASSWORD)
                .param("consent", "true")
        ).andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?registered"))

        assertThat(userRepository.findByEmail(email)!!.emailVerified).isFalse() // до верификации
        assertThat(recordingEmailSender.verificationLinks).hasSize(1)
        assertThat(recordingEmailSender.verificationLinks[0].first).isEqualTo(email)

        // 2. Извлекаем токен из захваченной ссылки и переходим по /verify-email.
        val link = recordingEmailSender.verificationLinks[0].second
        assertThat(link).contains("/verify-email").contains("token=")
        val token = link.substringAfter("token=")

        mockMvc.perform(get("/verify-email").param("token", token))
            .andExpect(status().isOk())
            .andExpect(model().attribute("success", true))

        // 3. email_verified=true.
        assertThat(userRepository.findByEmail(email)!!.emailVerified).isTrue()
    }

    @Test
    fun `e2e register → verify — невалидный токен не верифицирует`() {
        val email = "e2e-bad-${UUID.randomUUID()}@example.com"
        mockMvc.perform(
            post("/register").with(csrf())
                .param("email", email).param("password", PASSWORD).param("passwordConfirm", PASSWORD).param("consent", "true")
        ).andExpect(status().is3xxRedirection())

        mockMvc.perform(get("/verify-email").param("token", "totally-invalid-token"))
            .andExpect(model().attribute("success", false))

        assertThat(userRepository.findByEmail(email)!!.emailVerified).isFalse()
    }

    companion object {
        const val PASSWORD = "supersecret1"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}

/**
 * In-memory тест-двойник [EmailSender]: захватывает ссылки (верификация/сброс/инвайт) для проверок
 * в тестах. Регистрируется как @Primary — подменяет [com.birthday.app.user.service.LoggingEmailSender]
 * в контексте теста (реальная заглушка лишь логирует, ссылку не захватить).
 */
class RecordingEmailSender : EmailSender {
    val verificationLinks = mutableListOf<Pair<String, String>>()
    val passwordResetLinks = mutableListOf<Pair<String, String>>()
    val inviteLinks = mutableListOf<Pair<String, String>>()

    override fun sendVerification(email: String, link: String) {
        verificationLinks += email to link
    }

    override fun sendPasswordReset(email: String, link: String) {
        passwordResetLinks += email to link
    }

    override fun sendMemberInvite(email: String, link: String) {
        inviteLinks += email to link
    }
}
