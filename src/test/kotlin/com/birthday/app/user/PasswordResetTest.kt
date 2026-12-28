package com.birthday.app.user

import com.birthday.app.user.model.AuthToken
import com.birthday.app.user.model.AuthTokenType
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.AuthTokenRepository
import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.AuthTokenCodec
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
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
 * Интеграционные тесты сброса пароля (PLAN.md §5 M1.2, §7: токен из auth_tokens —
 * хэш, TTL 1ч, одноразовость). requestReset даёт одинаковый ответ для существующего и
 * несуществующего email (защита от user enumeration); resetPassword валидирует токен и
 * меняет пароль на BCrypt-хэш; невалидный/истёкший/использованный токен → ошибка.
 *
 * EmailSender — реальная заглушка LoggingEmailSender (просто логирует), моки не нужны:
 * токены для сброса создаются вручную через AuthTokenCodec с известным raw-токеном.
 *
 * Rate limiting (config/RateLimitFilter): класс делит default-тестовый контекст (и одну
 * карту счётчиков фильтра) с другими классами без @TestPropertySource — лимиты приподняты,
 * чтобы forgot-password/login POST'ов класса в пределах минутного окна не давали 429
 * (хрупкость границ: forgot 4≤5 — запас всего 1). Механика лимитов проверяется отдельно
 * в RateLimitTest (свой контекст, свои лимиты, injectable Clock).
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
class PasswordResetTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var authTokenRepository: AuthTokenRepository

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        authTokenRepository.deleteAll()
        userRepository.deleteAll()
    }

    @Test
    fun `запрос сброса - существующий email создаёт PASSWORD_RESET токен TTL 1ч`() {
        val email = "req-${UUID.randomUUID()}@example.com"
        val userId = createUser(email, "password123")
        val now = Instant.now()

        mockMvc.perform(post("/forgot-password").with(csrf()).param("email", email))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/forgot-password?sent"))

        val tokens = authTokenRepository.findByUserIdAndType(userId, AuthTokenType.PASSWORD_RESET)
        assertThat(tokens).hasSize(1)
        val token = tokens[0]
        assertThat(token.usedAt).isNull()
        assertThat(token.tokenHash).matches("[0-9a-f]{64}")   // в БД только хэш
        assertThat(token.expiresAt).isAfter(now.plus(50, ChronoUnit.MINUTES))  // TTL ~ 1ч
        assertThat(token.expiresAt).isBefore(now.plus(70, ChronoUnit.MINUTES))
    }

    @Test
    fun `запрос сброса - несуществующий email даёт тот же ответ и не создаёт токен`() {
        val tokensBefore = authTokenRepository.count()
        val missingEmail = "no-such-${UUID.randomUUID()}@example.com"

        mockMvc.perform(post("/forgot-password").with(csrf()).param("email", missingEmail))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/forgot-password?sent"))   // одинаковый ответ

        assertThat(userRepository.findByEmail(missingEmail)).isNull()
        assertThat(authTokenRepository.count()).isEqualTo(tokensBefore) // токен не создан
    }

    @Test
    fun `сброс валидным токеном - пароль меняется, вход со старым падает, с новым работает`() {
        val oldPassword = "oldpassword1"
        val newPassword = "newpassword2"
        val email = "reset-${UUID.randomUUID()}@example.com"
        val userId = createUser(email, oldPassword)
        val rawToken = createResetToken(userId)
        val oldHash = userRepository.findById(userId).orElseThrow().passwordHash

        mockMvc.perform(
            post("/reset-password")
                .with(csrf())
                .param("token", rawToken)
                .param("password", newPassword)
                .param("passwordConfirm", newPassword)
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?reset"))

        val user = userRepository.findById(userId).orElseThrow()
        assertThat(user.passwordHash).isNotEqualTo(oldHash)
        assertThat(user.passwordHash).startsWith("\$2")   // новый пароль — BCrypt
        val token = authTokenRepository.findByUserIdAndType(userId, AuthTokenType.PASSWORD_RESET).single()
        assertThat(token.usedAt).isNotNull()               // токен одноразовый

        // вход со старым паролем падает, с новым — работает
        mockMvc.perform(post("/login").with(csrf()).param("username", email).param("password", oldPassword))
            .andExpect(redirectedUrl("/login?error"))
        mockMvc.perform(post("/login").with(csrf()).param("username", email).param("password", newPassword))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
    }

    @Test
    fun `сброс невалидным токеном - ошибка, пароль не меняется`() {
        val email = "invalid-${UUID.randomUUID()}@example.com"
        val userId = createUser(email, "password123")
        val hashBefore = userRepository.findById(userId).orElseThrow().passwordHash

        mockMvc.perform(
            post("/reset-password")
                .with(csrf())
                .param("token", "unknown-token-xyz")
                .param("password", "newpassword2")
                .param("passwordConfirm", "newpassword2")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/reset-password"))
            .andExpect(content().string(containsString("Ссылка недействительна")))

        assertThat(userRepository.findById(userId).orElseThrow().passwordHash).isEqualTo(hashBefore)
    }

    @Test
    fun `сброс истёкшим токеном - ошибка, пароль не меняется`() {
        val email = "expired-${UUID.randomUUID()}@example.com"
        val userId = createUser(email, "password123")
        val rawToken = createResetToken(userId, expired = true)
        val hashBefore = userRepository.findById(userId).orElseThrow().passwordHash

        mockMvc.perform(
            post("/reset-password")
                .with(csrf())
                .param("token", rawToken)
                .param("password", "newpassword2")
                .param("passwordConfirm", "newpassword2")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/reset-password"))
            .andExpect(content().string(containsString("Ссылка недействительна")))

        assertThat(userRepository.findById(userId).orElseThrow().passwordHash).isEqualTo(hashBefore)
    }

    @Test
    fun `сброс использованным токеном - ошибка, пароль не меняется`() {
        val email = "used-${UUID.randomUUID()}@example.com"
        val userId = createUser(email, "password123")
        val rawToken = createResetToken(userId, used = true)
        val hashBefore = userRepository.findById(userId).orElseThrow().passwordHash

        mockMvc.perform(
            post("/reset-password")
                .with(csrf())
                .param("token", rawToken)
                .param("password", "newpassword2")
                .param("passwordConfirm", "newpassword2")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/reset-password"))
            .andExpect(content().string(containsString("Ссылка недействительна")))

        assertThat(userRepository.findById(userId).orElseThrow().passwordHash).isEqualTo(hashBefore)
    }

    @Test
    fun `GET reset-password с валидным токеном показывает форму сброса`() {
        val userId = createUser("get-valid-${UUID.randomUUID()}@example.com", "password123")
        val rawToken = createResetToken(userId)

        mockMvc.perform(get("/reset-password").param("token", rawToken))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/reset-password"))
            .andExpect(model().attributeExists("form"))
            .andExpect(model().attributeDoesNotExist("error"))
            .andExpect(content().string(containsString("Новый пароль")))
    }

    @Test
    fun `GET reset-password с невалидным токеном - сообщение об ошибке, формы нет`() {
        mockMvc.perform(get("/reset-password").param("token", "invalid-token-xyz"))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/reset-password"))
            .andExpect(model().attributeExists("error"))
            .andExpect(model().attributeDoesNotExist("form"))
            .andExpect(content().string(containsString("Ссылка недействительна")))
    }

    @Test
    fun `GET reset-password без токена - сообщение об ошибке`() {
        mockMvc.perform(get("/reset-password"))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/reset-password"))
            .andExpect(model().attributeExists("error"))
            .andExpect(content().string(containsString("Ссылка недействительна")))
    }

    @Test
    fun `GET forgot-password с param sent показывает info-алерт shared-фрагмента`() {
        mockMvc.perform(get("/forgot-password").param("sent", "1"))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/forgot-password"))
            .andExpect(content().string(containsString("alert alert-info")))
            .andExpect(content().string(
                containsString("Если этот адрес есть в системе, мы отправили письмо со ссылкой для сброса пароля.")
            ))
    }

    @Test
    fun `сброс - пароль длиннее 72 байт отклоняется с ошибкой поля, а не 500`() {
        // M2: 37 кириллических символов = 74 байта UTF-8 > лимита BCrypt (72 байта).
        val userId = createUser("longpw-reset-${UUID.randomUUID()}@example.com", "password123")
        val rawToken = createResetToken(userId)
        val hashBefore = userRepository.findById(userId).orElseThrow().passwordHash
        val password = "я".repeat(37)

        mockMvc.perform(
            post("/reset-password")
                .with(csrf())
                .param("token", rawToken)
                .param("password", password)
                .param("passwordConfirm", password)
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/reset-password"))
            .andExpect(model().attributeHasFieldErrors("form", "password"))

        assertThat(userRepository.findById(userId).orElseThrow().passwordHash).isEqualTo(hashBefore)
        // Токен не потреблён — валидация упала до потребления
        val token = authTokenRepository.findByUserIdAndType(userId, AuthTokenType.PASSWORD_RESET).single()
        assertThat(token.usedAt).isNull()
    }

    @Test
    fun `повторный запрос сброса - предыдущие неиспользованные токены гасятся`() {
        val email = "repeat-${UUID.randomUUID()}@example.com"
        val userId = createUser(email, "password123")
        val firstRawToken = createResetToken(userId) // «старый» токен с известным raw
        val oldHash = AuthTokenCodec.hash(firstRawToken)

        mockMvc.perform(post("/forgot-password").with(csrf()).param("email", email))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/forgot-password?sent"))

        val tokens = authTokenRepository.findByUserIdAndType(userId, AuthTokenType.PASSWORD_RESET)
        assertThat(tokens).hasSize(2)
        val oldToken = tokens.single { it.tokenHash == oldHash }
        assertThat(oldToken.usedAt).isNotNull() // старый токен погашен — ссылка больше не рабочая
        val newToken = tokens.single { it.tokenHash != oldHash }
        assertThat(newToken.usedAt).isNull()    // новый токен пригоден
    }

    @Test
    fun `запрос сброса - email регистронезависим (нормализация)`() {
        val email = "forgot-case-${UUID.randomUUID()}@example.com"
        val userId = createUser(email, "password123")

        mockMvc.perform(post("/forgot-password").with(csrf()).param("email", email.uppercase()))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/forgot-password?sent"))

        val tokens = authTokenRepository.findByUserIdAndType(userId, AuthTokenType.PASSWORD_RESET)
        assertThat(tokens).hasSize(1)
        assertThat(tokens[0].usedAt).isNull()
    }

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

    private fun createResetToken(userId: Long, expired: Boolean = false, used: Boolean = false): String {
        val rawToken = AuthTokenCodec.newRawToken()
        authTokenRepository.saveAndFlush(
            AuthToken().apply {
                this.userId = userId
                this.type = AuthTokenType.PASSWORD_RESET
                tokenHash = AuthTokenCodec.hash(rawToken)
                expiresAt = if (expired) {
                    Instant.now().minus(1, ChronoUnit.HOURS)
                } else {
                    Instant.now().plus(1, ChronoUnit.HOURS)
                }
                if (used) usedAt = Instant.now()
            }
        )
        return rawToken
    }

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
