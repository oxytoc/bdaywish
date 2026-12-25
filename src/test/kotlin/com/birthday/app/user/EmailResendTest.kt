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
import org.springframework.mock.web.MockHttpSession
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
import org.hamcrest.Matchers.not
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.util.UUID

/**
 * Интеграционные тесты resend-flow верификации email (PLAN.md §5 M4 чек-лист: «Верификация email:
 * resend-flow»): POST `/resend-verification` (залогиненный пользователь, кнопка на дашборде) создаёт
 * НОВЫЙ токен EMAIL_VERIFY и гасит старый; rate-limit (`app.rate-limit.resend-verification-per-minute`);
 * **общий ответ** — одинаковый редирект+flash независимо от статуса верификации (без раскрытия
 * существования/статуса email, PLAN §7 user enumeration — паттерн `/forgot-password`).
 *
 * Выбор подхода (задокументирован): resend-КНОПКА для залогиненного пользователя (его же email) —
 * вместо публичного POST по email; общий ответ не раскрывает статус верификации.
 *
 * Тест-двойник [RecordingEmailSender] (@Primary, из [RegisterVerifyE2ETest]) захватывает ссылки.
 * Rate-limit: разные IP на тест (бакет IP+path) + заниженные лимиты (@TestPropertySource).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.register-per-minute=1000",
        "app.rate-limit.login-per-minute=1000",
        "app.rate-limit.resend-verification-per-minute=2",
    ],
)
class EmailResendTest {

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
    fun `resend — новый EMAIL_VERIFY токен, старый гасится`() {
        val ip = "10.80.0.1"
        val email = "resend-${UUID.randomUUID()}@example.com"
        register(email, ip)
        val oldToken = recording.verificationLinks.last().second.substringAfter("token=")

        val session = login(email)
        recording.verificationLinks.clear()

        mockMvc.perform(resendPost(session, ip))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))

        assertThat(recording.verificationLinks).hasSize(1)
        val newToken = recording.verificationLinks.last().second.substringAfter("token=")
        assertThat(newToken).isNotEqualTo(oldToken)

        // Старый токен погашен (resend гасит неиспользованные EMAIL_VERIFY).
        mockMvc.perform(get("/verify-email").param("token", oldToken))
            .andExpect(model().attribute("success", false))
        // Новый токен валиден.
        mockMvc.perform(get("/verify-email").param("token", newToken))
            .andExpect(model().attribute("success", true))
        assertThat(userRepository.findByEmail(email)!!.emailVerified).isTrue()
    }

    @Test
    fun `resend — rate-limit превышение лимита (2 в мин) даёт 429`() {
        val ip = "10.80.0.2"
        val email = "rl-${UUID.randomUUID()}@example.com"
        register(email, ip)
        val session = login(email)

        mockMvc.perform(resendPost(session, ip)).andExpect(status().is3xxRedirection()) // 1 — ок
        mockMvc.perform(resendPost(session, ip)).andExpect(status().is3xxRedirection()) // 2 — ок (лимит 2)
        mockMvc.perform(resendPost(session, ip)).andExpect(status().isTooManyRequests()) // 3 — 429
    }

    @Test
    fun `resend — подтверждённый email общий ответ, новый токен НЕ выдаётся`() {
        val ip = "10.80.0.3"
        val email = "verified-${UUID.randomUUID()}@example.com"
        register(email, ip)
        // Верифицируем через захваченную ссылку.
        val token = recording.verificationLinks.last().second.substringAfter("token=")
        mockMvc.perform(get("/verify-email").param("token", token)).andExpect(model().attribute("success", true))

        val session = login(email)
        recording.verificationLinks.clear()

        // Resend для уже верифицированного — тот же общий редирект (без раскрытия статуса), но без письма.
        mockMvc.perform(resendPost(session, ip))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
        assertThat(recording.verificationLinks).isEmpty() // уже верифицирован → письмо не отправляется
    }

    @Test
    fun `resend — без аутентификации → редирект (защищённый эндпоинт)`() {
        mockMvc.perform(post("/resend-verification").with(csrf()))
            .andExpect(status().is3xxRedirection()) // Spring Security → /login (anyRequest().authenticated())
    }

    @Test
    fun `дашборд — кнопка «Отправить письмо повторно» у неподтверждённого email, исчезает после верификации`() {
        val email = "dash-${UUID.randomUUID()}@example.com"
        register(email, "10.80.0.4")
        val session = login(email)

        // Неподтверждённый email → кнопка resend на дашборде (валидирует Thymeleaf-ветку th:unless).
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Отправить письмо повторно")))

        // Верифицируем через захваченную ссылку.
        val token = recording.verificationLinks.last().second.substringAfter("token=")
        mockMvc.perform(get("/verify-email").param("token", token)).andExpect(model().attribute("success", true))

        // Подтверждённый email → кнопка исчезает (бейдж «Email подтверждён»).
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString("Отправить письмо повторно"))))
            .andExpect(content().string(containsString("Email подтверждён")))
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

    private fun login(email: String): MockHttpSession {
        val result = mockMvc.perform(
            post("/login").with(csrf()).param("username", email).param("password", PASSWORD)
        ).andExpect(status().is3xxRedirection()).andReturn()
        return result.request.getSession(false) as MockHttpSession
    }

    private fun resendPost(session: MockHttpSession, ip: String) =
        post("/resend-verification").session(session).with(csrf()).with(ipProcessor(ip))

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
