package com.birthday.app.user

import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.view
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.util.UUID

/**
 * Интеграционные тесты входа/выхода и правил доступа (PLAN.md §5 M1.2, §7):
 * успешный логин → 302 на /dashboard + серверная сессия; неверный пароль и
 * несуществующий email → /login?error (без раскрытия деталей); logout → /login?logout;
 * /dashboard без аутентификации → 302 на /login; /login публичен; POST без CSRF → 403.
 *
 * Rate limiting (config/RateLimitFilter): класс делит default-тестовый контекст (и одну
 * карту счётчиков фильтра) с другими классами без @TestPropertySource — лимиты приподняты,
 * чтобы login/register POST'ов класса в пределах минутного окна не давали 429
 * (хрупкость границ: без надбавки login 8≤10, forgot 4≤5). Механика лимитов проверяется
 * отдельно в RateLimitTest (свой контекст, свои лимиты, injectable Clock).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.register-per-minute=1000",
        "app.rate-limit.login-per-minute=1000",
        "app.rate-limit.forgot-password-per-minute=1000",
    ],
)
class LoginTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        userRepository.deleteAll()
    }

    @Test
    fun `логин - успешный вход даёт 302 на dashboard и создаёт серверную сессию`() {
        val email = "login-${UUID.randomUUID()}@example.com"
        val password = "password123"
        createUser(email, password)

        val result = mockMvc.perform(
            post("/login")
                .with(csrf())
                .param("username", email)
                .param("password", password)
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
            .andReturn()

        // серверная сессия создана (без JWT) и содержит SecurityContext
        val session = result.request.getSession(false)
        assertThat(session).isNotNull()
        val mockSession = session as MockHttpSession
        assertThat(mockSession.getAttribute("SPRING_SECURITY_CONTEXT")).isNotNull()

        // аутентифицированный доступ к /dashboard с этой сессией; логин без верификации НЕ
        // блокируется — на дашборде бейдж «подтвердите email» (решение M1.2)
        mockMvc.perform(get("/dashboard").session(mockSession))
            .andExpect(status().isOk())
            .andExpect(view().name("user/dashboard"))
            .andExpect(content().string(containsString("Подтвердите email")))
    }

    @Test
    fun `логин - неверный пароль даёт 302 на login error`() {
        val email = "badpass-${UUID.randomUUID()}@example.com"
        createUser(email, "correct-password")

        mockMvc.perform(
            post("/login")
                .with(csrf())
                .param("username", email)
                .param("password", "wrong-password")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?error"))
    }

    @Test
    fun `логин - несуществующий email даёт 302 на login error без раскрытия деталей`() {
        mockMvc.perform(
            post("/login")
                .with(csrf())
                .param("username", "no-such-${UUID.randomUUID()}@example.com")
                .param("password", "whatever123")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?error"))
    }

    @Test
    fun `logout - POST logout с CSRF даёт 302 на login logout`() {
        val email = "logout-${UUID.randomUUID()}@example.com"
        createUser(email, "password123")

        // логин, затем выход с той же сессией
        val loginResult = mockMvc.perform(
            post("/login").with(csrf()).param("username", email).param("password", "password123")
        ).andExpect(status().is3xxRedirection()).andReturn()

        val session = loginResult.request.getSession(false) as MockHttpSession
        mockMvc.perform(post("/logout").with(csrf()).session(session))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?logout"))
    }

    @Test
    fun `доступ - dashboard без аутентификации редиректит на login`() {
        mockMvc.perform(get("/dashboard"))
            .andExpect(status().is3xxRedirection())
            // LoginUrlAuthenticationEntryPoint отдаёт абсолютный URL схемы/хоста запроса
            .andExpect { result -> assertThat(result.response.redirectedUrl).endsWith("/login") }
    }

    @Test
    fun `доступ - страница login открыта без аутентификации`() {
        mockMvc.perform(get("/login"))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/login"))
    }

    @Test
    fun `доступ - login с query-параметрами flash рендерит алерты shared-фрагмента`() {
        mockMvc.perform(get("/login").param("registered", "1").param("logout", "1"))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/login"))
            .andExpect(content().string(containsString("alert alert-success")))
            .andExpect(content().string(
                containsString("Регистрация прошла успешно. Проверьте почту и подтвердите email, затем войдите.")
            ))
            .andExpect(content().string(containsString("alert alert-info")))
            .andExpect(content().string(containsString("Вы вышли из системы.")))
    }

    @Test
    fun `csrf - POST register без CSRF токена отклоняется дружелюбным редиректом`() {
        // Формат отказа — редирект на /login?expired (CustomAccessDeniedHandler: HTML-запрос
        // без Accept → browser-ветка «сессия истекла»; раньше был голый 403). Отказ намерен:
        // запрос НЕ обрабатывается (пользователь не создаётся).
        mockMvc.perform(
            post("/register")
                .param("email", "csrf-${UUID.randomUUID()}@example.com")
                .param("password", "supersecret1")
                .param("passwordConfirm", "supersecret1")
                .param("consent", "true")
            // намеренно БЕЗ .with(csrf())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?expired"))
    }

    @Test
    fun `fixation - id сессии меняется после логина (защита от session fixation)`() {
        val email = "fixation-${UUID.randomUUID()}@example.com"
        createUser(email, "password123")

        // «Долюдина» — сессия с известным id, как если бы она возникла до логина.
        val preSession = MockHttpSession(null, "pre-login-session-id")

        val result = mockMvc.perform(
            post("/login")
                .session(preSession)
                .with(csrf())
                .param("username", email)
                .param("password", "password123")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
            .andReturn()

        val session = result.request.getSession(false)
        assertThat(session).isNotNull()
        // Fixation-гард: id сессии после логинa ИЗМЕНИЛСЯ (changeSessionId)
        assertThat(session!!.id).isNotEqualTo("pre-login-session-id")
        assertThat(session.getAttribute("SPRING_SECURITY_CONTEXT")).isNotNull()
    }

    @Test
    fun `логин - email регистронезависим (нормализация trim + lowercase)`() {
        val email = "case-${UUID.randomUUID()}@example.com" // хранится в lowercase
        createUser(email, "password123")

        // Логин другим регистром — работает (UserDetailsService нормализует email)
        mockMvc.perform(
            post("/login")
                .with(csrf())
                .param("username", email.uppercase())
                .param("password", "password123")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
    }

    private fun createUser(email: String, rawPassword: String) {
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(rawPassword)
                consentGivenAt = Instant.now()
                emailVerified = false
            }
        )
    }

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
