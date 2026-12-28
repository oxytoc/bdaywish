package com.birthday.app.user

import com.birthday.app.user.model.AuthToken
import com.birthday.app.user.model.AuthTokenType
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.AuthTokenRepository
import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.AuthTokenCodec
import org.assertj.core.api.Assertions.assertThat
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.view
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Интеграционные тесты инвалидации живых сессий (PLAN.md §5 M6: «Инвалидация живых сессий
 * после смены/сброса пароля»; ограничение M1.2 закрыто):
 * - сессия пользователя регистрируется трекинг-фильтром ([com.birthday.app.config.UserSessionTrackingFilter])
 *   на аутентифицированных запросах;
 * - сброс пароля гасит ВСЕ сессии пользователя (MockHttpSession становится невалидной,
 *   SecurityContext очищен) — следующий запрос → 302 на /login;
 * - вход после сброса со СТАРЫМ паролем невозможен, с новым — создаёт новую сессию;
 * - сессии ДРУГОГО пользователя не затронуты (изоляция инвалидации).
 *
 * Сброс пароля — публичный POST `/reset-password` по токену из `auth_tokens`
 * (паттерн PasswordResetTest.createResetToken).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.forgot-password-per-minute=1000",
        "app.rate-limit.login-per-minute=1000",
    ],
)
class SessionInvalidationTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var authTokenRepository: AuthTokenRepository
    @Autowired private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        authTokenRepository.deleteAll()
        userRepository.deleteAll()
    }

    @Test
    fun `сброс пароля гасит живую сессию пользователя — следующий запрос требует логин`() {
        val email = "reset-session-${UUID.randomUUID().toString().take(8)}@example.com"
        val userId = createUser(email, OLD_PASSWORD)
        val session = login(email, OLD_PASSWORD)

        // Аутентифицированный запрос — трекинг-фильтр регистрирует сессию в реестре
        mockMvc.perform(get("/profile").session(session))
            .andExpect(status().isOk())

        // Сброс пароля по токену (публичный POST, без сессии жертвы)
        val rawToken = createResetToken(userId)
        mockMvc.perform(
            post("/reset-password").with(csrf())
                .param("token", rawToken)
                .param("password", NEW_PASSWORD)
                .param("passwordConfirm", NEW_PASSWORD),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?reset"))

        // Живая сессия погашена: невалидна (MockHttpSession.getAttribute после invalidate
        // бросает ISE — проверяем только флаг инвалидации)
        assertThat(session.isInvalid).isTrue()

        // Следующий запрос с погашенной сессией → 302 на /login (authenticated требуется)
        mockMvc.perform(get("/profile").session(session))
            .andExpect(status().is3xxRedirection())
            .andExpect { result -> assertThat(result.response.redirectedUrl).endsWith("/login") }

        // Старый пароль больше не работает; новый — создаёт НОВУЮ сессию
        mockMvc.perform(post("/login").with(csrf()).param("username", email).param("password", OLD_PASSWORD))
            .andExpect(redirectedUrl("/login?error"))
        val newSession = login(email, NEW_PASSWORD)
        mockMvc.perform(get("/profile").session(newSession))
            .andExpect(status().isOk())
    }

    @Test
    fun `инвалидация изолирована — сессии ДРУГОГО пользователя не затронуты`() {
        val email1 = "victim-${UUID.randomUUID().toString().take(8)}@example.com"
        val email2 = "bystander-${UUID.randomUUID().toString().take(8)}@example.com"
        val userId1 = createUser(email1, OLD_PASSWORD)
        createUser(email2, OLD_PASSWORD)
        val session1 = login(email1, OLD_PASSWORD)
        val session2 = login(email2, OLD_PASSWORD)
        mockMvc.perform(get("/profile").session(session1)).andExpect(status().isOk())
        mockMvc.perform(get("/profile").session(session2)).andExpect(status().isOk())

        // Сброс пароля пользователя 1
        val rawToken = createResetToken(userId1)
        mockMvc.perform(
            post("/reset-password").with(csrf())
                .param("token", rawToken)
                .param("password", NEW_PASSWORD)
                .param("passwordConfirm", NEW_PASSWORD),
        )
            .andExpect(status().is3xxRedirection())

        // Сессия жертвы погашена, сессия bystander'а — ЖИВА (изоляция)
        assertThat(session1.isInvalid).isTrue()
        assertThat(session2.isInvalid).isFalse()
        mockMvc.perform(get("/profile").session(session2))
            .andExpect(status().isOk())
    }

    @Test
    fun `невалидный токен сброса — сессия НЕ гасится`() {
        val email = "invalid-reset-${UUID.randomUUID().toString().take(8)}@example.com"
        createUser(email, OLD_PASSWORD)
        val session = login(email, OLD_PASSWORD)
        mockMvc.perform(get("/profile").session(session)).andExpect(status().isOk())

        // Сброс с невалидным токеном — отказ (view reset-password с ошибкой), сессия жива
        mockMvc.perform(
            post("/reset-password").with(csrf())
                .param("token", "unknown-token-xyz")
                .param("password", NEW_PASSWORD)
                .param("passwordConfirm", NEW_PASSWORD),
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/reset-password"))
            .andExpect(model().attributeExists("error"))

        assertThat(session.isInvalid).isFalse()
        mockMvc.perform(get("/profile").session(session))
            .andExpect(status().isOk())
    }

    // ------------------------------------------------------------------
    // Helpers (паттерны PasswordResetTest / WorkspaceFlowTest)
    // ------------------------------------------------------------------

    private fun createUser(email: String, rawPassword: String): Long {
        val user = userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(rawPassword)
                consentGivenAt = Instant.now()
            }
        )
        return user.id!!
    }

    private fun createResetToken(userId: Long): String {
        val rawToken = AuthTokenCodec.newRawToken()
        authTokenRepository.saveAndFlush(
            AuthToken().apply {
                this.userId = userId
                type = AuthTokenType.PASSWORD_RESET
                tokenHash = AuthTokenCodec.hash(rawToken)
                expiresAt = Instant.now().plus(1, ChronoUnit.HOURS)
            }
        )
        return rawToken
    }

    private fun login(email: String, password: String): MockHttpSession {
        val result = mockMvc.perform(
            post("/login").with(csrf())
                .param("username", email)
                .param("password", password),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
            .andReturn()
        return result.request.getSession(false) as MockHttpSession
    }

    companion object {
        const val OLD_PASSWORD = "oldpassword1"
        const val NEW_PASSWORD = "newpassword2"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}