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
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.view
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Интеграционные тесты подтверждения email (PLAN.md §5 M1.2, §7): валидный токен →
 * emailVerified=true + usedAt; невалидный/истёкший/повторно использованный/чужого типа/
 * отсутствующий токен → одинаковое сообщение об ошибке, флаг не меняется.
 *
 * Токены создаются вручную через [AuthTokenCodec] (известный raw-токен + его SHA-256 хэш
 * в БД) — это детерминированно проверяет логику верификации без перехвата письма.
 * Сам факт, что регистрация кладёт в БД хэш и отправляет открытый токен, покрыт
 * RegistrationTest (создание токена EMAIL_VERIFY с валидным хэшем) + кодом UserService.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class EmailVerificationTest {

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
    fun `валидный токен EMAIL_VERIFY - emailVerified становится true, usedAt проставляется`() {
        val (userId, rawToken) = createToken(AuthTokenType.EMAIL_VERIFY)

        mockMvc.perform(get("/verify-email").param("token", rawToken))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/verify-result"))
            .andExpect(model().attribute("success", true))
            .andExpect(content().string(containsString("Email успешно подтверждён")))

        assertThat(userRepository.findById(userId).orElseThrow().emailVerified).isTrue()
        val token = authTokenRepository.findByUserIdAndType(userId, AuthTokenType.EMAIL_VERIFY).single()
        assertThat(token.usedAt).isNotNull()
    }

    @Test
    fun `неизвестный токен - ошибка, флаг не меняется`() {
        val (userId, _) = createToken(AuthTokenType.EMAIL_VERIFY)

        mockMvc.perform(get("/verify-email").param("token", "totally-unknown-token"))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/verify-result"))
            .andExpect(model().attribute("success", false))
            .andExpect(content().string(containsString("Ссылка недействительна")))

        assertThat(userRepository.findById(userId).orElseThrow().emailVerified).isFalse()
    }

    @Test
    fun `истёкший токен - ошибка, флаг не меняется`() {
        val (userId, rawToken) = createToken(AuthTokenType.EMAIL_VERIFY, expired = true)

        mockMvc.perform(get("/verify-email").param("token", rawToken))
            .andExpect(status().isOk())
            .andExpect(model().attribute("success", false))

        assertThat(userRepository.findById(userId).orElseThrow().emailVerified).isFalse()
        val token = authTokenRepository.findByUserIdAndType(userId, AuthTokenType.EMAIL_VERIFY).single()
        assertThat(token.usedAt).isNull() // истёкший токен не помечается использованным
    }

    @Test
    fun `повторно использованный токен - ошибка, флаг не меняется`() {
        val (userId, rawToken) = createToken(AuthTokenType.EMAIL_VERIFY, used = true)

        mockMvc.perform(get("/verify-email").param("token", rawToken))
            .andExpect(status().isOk())
            .andExpect(model().attribute("success", false))

        assertThat(userRepository.findById(userId).orElseThrow().emailVerified).isFalse()
    }

    @Test
    fun `валидный токен используется дважды - второй раз ошибка (атомарное потребление, M3)`() {
        val (userId, rawToken) = createToken(AuthTokenType.EMAIL_VERIFY)

        mockMvc.perform(get("/verify-email").param("token", rawToken))
            .andExpect(status().isOk())
            .andExpect(model().attribute("success", true))

        // Повторное использование того же токена: условный UPDATE usedAt вернёт 0 строк
        // (TOCTOU-гонка закрыта — consumption атомарный).
        mockMvc.perform(get("/verify-email").param("token", rawToken))
            .andExpect(status().isOk())
            .andExpect(model().attribute("success", false))

        assertThat(userRepository.findById(userId).orElseThrow().emailVerified).isTrue()
    }

    @Test
    fun `токен чужого типа PASSWORD_RESET не подтверждает email`() {
        val (userId, rawToken) = createToken(AuthTokenType.PASSWORD_RESET)

        mockMvc.perform(get("/verify-email").param("token", rawToken))
            .andExpect(status().isOk())
            .andExpect(model().attribute("success", false))

        assertThat(userRepository.findById(userId).orElseThrow().emailVerified).isFalse()
    }

    @Test
    fun `verify-email без токена - ошибка, одинаковое сообщение`() {
        mockMvc.perform(get("/verify-email"))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/verify-result"))
            .andExpect(model().attribute("success", false))
            .andExpect(content().string(containsString("Ссылка недействительна")))
    }

    /** Создаёт пользователя и токен [tokenType]; при [expired]/[used] проставляет соответствующие поля. Возвращает пару (userId, rawToken). */
    private fun createToken(
        tokenType: AuthTokenType,
        expired: Boolean = false,
        used: Boolean = false,
    ): Pair<Long, String> {
        val user = userRepository.saveAndFlush(
            User().apply {
                email = "verify-${UUID.randomUUID()}@example.com"
                passwordHash = passwordEncoder.encode("password123")
                consentGivenAt = Instant.now()
            }
        )
        val rawToken = AuthTokenCodec.newRawToken()
        authTokenRepository.saveAndFlush(
            AuthToken().apply {
                userId = user.id!!
                this.type = tokenType
                tokenHash = AuthTokenCodec.hash(rawToken)
                expiresAt = if (expired) {
                    Instant.now().minus(1, ChronoUnit.HOURS)
                } else {
                    Instant.now().plus(24, ChronoUnit.HOURS)
                }
                if (used) usedAt = Instant.now()
            }
        )
        return user.id!! to rawToken
    }

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
