package com.birthday.app.user

import com.birthday.app.user.repository.UserRepository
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
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.hamcrest.Matchers.containsString
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.util.UUID

/**
 * Интеграционные тесты публичной повторной отправки письма верификации email БЕЗ логина
 * (M10.3, POST/GET `/resend-verification-email`):
 * - письмо уходит, старый EMAIL_VERIFY-токен гасится, новый валиден;
 * - **anti-enumeration**: несуществующий email и уже верифицированный email получают
 *   ОДИНАКОВЫЙ ответ (редирект `?sent`), письмо не отправляется (паттерн `/forgot-password`);
 * - rate-limit 3/мин (дефолт `app.rate-limit.resend-verification-email-per-minute`):
 *   4-я попытка в окне → 429;
 * - форма рендерится публично (GET — без логина), ссылка есть на /login;
 * - дашборд-resend (залогиненный, `/resend-verification`) не затронут — отдельный
 *   EmailResendTest.
 *
 * Тест-двойник [RecordingEmailSender] (@Primary, из [RegisterVerifyE2ETest]).
 * Rate-limit: разные IP на тест (бакет IP+path); лимит нового пути НЕ переопределяется —
 * проверяется дефолт 3/мин.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.register-per-minute=1000",
        "app.rate-limit.login-per-minute=1000",
    ],
)
class ResendVerificationEmailTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var recording: RecordingEmailSender

    @TestConfiguration
    class Config {
        @Bean @Primary fun recordingEmailSender(): RecordingEmailSender = RecordingEmailSender()
    }

    @BeforeEach
    fun cleanDb() {
        recording.verificationLinks.clear()
        userRepository.deleteAll()
    }

    @Test
    fun `публичный resend — письмо уходит, старый токен гасится, новый валиден`() {
        val ip = "10.92.0.1"
        val email = "pub-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, ip)
        val oldToken = recording.verificationLinks.last().second.substringAfter("token=")
        recording.verificationLinks.clear()

        mockMvc.perform(resendPost(ip, email))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/resend-verification-email?sent"))

        assertThat(recording.verificationLinks).hasSize(1)
        assertThat(recording.verificationLinks.last().first).isEqualTo(email)
        val newToken = recording.verificationLinks.last().second.substringAfter("token=")
        assertThat(newToken).isNotEqualTo(oldToken)

        // Старый токен погашен (resend гасит неиспользованные EMAIL_VERIFY), новый валиден.
        mockMvc.perform(get("/verify-email").param("token", oldToken))
            .andExpect(model().attribute("success", false))
        mockMvc.perform(get("/verify-email").param("token", newToken))
            .andExpect(model().attribute("success", true))
    }

    @Test
    fun `anti-enumeration — несуществующий email — одинаковый ответ, без письма`() {
        val email = "nobody-${UUID.randomUUID().toString().take(8)}@example.com"
        assertThat(userRepository.findByEmail(email)).isNull()

        mockMvc.perform(resendPost("10.92.0.2", email))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/resend-verification-email?sent"))
        assertThat(recording.verificationLinks).isEmpty()
    }

    @Test
    fun `anti-enumeration — верифицированный email — одинаковый ответ, без письма`() {
        val email = "verified-pub-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.92.0.3")
        val token = recording.verificationLinks.last().second.substringAfter("token=")
        mockMvc.perform(get("/verify-email").param("token", token))
            .andExpect(model().attribute("success", true))
        assertThat(userRepository.findByEmail(email)!!.emailVerified).isTrue()
        recording.verificationLinks.clear()

        // Тот же ответ, что и для несуществующего email (сравните с предыдущим тестом).
        mockMvc.perform(resendPost("10.92.0.4", email))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/resend-verification-email?sent"))
        assertThat(recording.verificationLinks).isEmpty()
    }

    @Test
    fun `rate-limit — 3 в минуту — 4-я попытка даёт 429`() {
        val ip = "10.92.0.5"
        val email = "rl-pub-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, ip)

        // Дефолтный лимит нового пути — 3/мин (app.rate-limit.resend-verification-email-per-minute).
        repeat(3) {
            mockMvc.perform(resendPost(ip, email)).andExpect(status().is3xxRedirection())
        }
        mockMvc.perform(resendPost(ip, email)).andExpect(status().isTooManyRequests())
    }

    @Test
    fun `некорректный формат email — ошибка валидации, письмо не уходит`() {
        mockMvc.perform(resendPost("10.92.0.6", "not-an-email"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Укажите корректный email")))
        assertThat(recording.verificationLinks).isEmpty()
    }

    @Test
    fun `GET форма публична — рендерится без логина — ссылка есть на login-странице`() {
        mockMvc.perform(get("/resend-verification-email"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("resend-verification-email")))

        // Ссылка «Не пришло письмо подтверждения?» на /login (и подсказка после регистрации).
        mockMvc.perform(get("/login"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Не пришло письмо подтверждения?")))
        mockMvc.perform(get("/login").param("registered", ""))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("/resend-verification-email")))
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun register(email: String, ip: String) {
        mockMvc.perform(
            post("/register").with(csrf()).with(ipProcessor(ip))
                .param("email", email).param("password", PASSWORD).param("passwordConfirm", PASSWORD).param("consent", "true")
        ).andExpect(status().is3xxRedirection())
    }

    private fun resendPost(ip: String, email: String) =
        post("/resend-verification-email").with(csrf()).with(ipProcessor(ip)).param("email", email)

    private fun ipProcessor(ip: String): RequestPostProcessor =
        RequestPostProcessor { request -> request.remoteAddr = ip; request }

    companion object {
        const val PASSWORD = "supersecret1"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
