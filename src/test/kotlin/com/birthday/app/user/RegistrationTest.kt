package com.birthday.app.user

import com.birthday.app.user.model.AuthTokenType
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.AuthTokenRepository
import com.birthday.app.user.repository.UserRepository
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.view
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Интеграционные тесты регистрации (PLAN.md §5 M1.2, §7): создание User с BCrypt-хэшем,
 * согласием 152-ФЗ (consentGivenAt), флагом emailVerified=false и токеном EMAIL_VERIFY
 * (хэш в БД, TTL ~24ч). Плюс серверная валидация формы (невалидный email, короткий пароль,
 * отсутствие пароля, consent=false, дубль email, несовпадение паролей).
 *
 * Паттерн — как в UserPersistenceTest/FlywaySchemaTest: реальный PostgreSQL из
 * Testcontainers + @ServiceConnection. MockMvc-запросы коммитятся в БД, поэтому
 * состояние чистится в @BeforeEach (у тест-контекста нет общей транзакции с запросом).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
// Rate limiting (config/RateLimitFilter) не должен мешать 11 POST /register этого класса
// в пределах одного минутного окна: лимит для класса повышен. Сам лимитирующая
// механика проверяется отдельно в RateLimitTest (свой маленький лимит + injectable Clock).
@TestPropertySource(properties = ["app.rate-limit.register-per-minute=1000"])
class RegistrationTest {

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
    fun `регистрация - успех, User с BCrypt, согласием, токеном EMAIL_VERIFY TTL 24ч`() {
        val email = "ok-${UUID.randomUUID()}@example.com"
        val rawPassword = "supersecret1"

        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", email)
                .param("password", rawPassword)
                .param("passwordConfirm", rawPassword)
                .param("fullName", "Иванов Иван")
                .param("consent", "true")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?registered"))

        val user = userRepository.findByEmail(email)
        assertThat(user).isNotNull()
        assertThat(user!!.passwordHash).isNotEqualTo(rawPassword)   // не plaintext
        assertThat(user.passwordHash).startsWith("\$2")              // BCrypt-вид ($2a/$2b/$2y)
        assertThat(user.passwordHash).hasSize(60)                    // стандартная длина BCrypt
        assertThat(user.consentGivenAt).isNotNull()                  // согласие 152-ФЗ зафиксировано
        assertThat(user.emailVerified).isFalse()
        assertThat(user.fullName).isEqualTo("Иванов Иван")

        // Токен EMAIL_VERIFY создан: хэш (не открытый токен), TTL ~ +24ч, не использован
        val tokens = authTokenRepository.findByUserIdAndType(user.id!!, AuthTokenType.EMAIL_VERIFY)
        assertThat(tokens).hasSize(1)
        val token = tokens[0]
        assertThat(token.usedAt).isNull()
        assertThat(token.tokenHash).hasSize(64)                       // SHA-256 hex
        assertThat(token.tokenHash).matches("[0-9a-f]{64}")
        val now = Instant.now()
        assertThat(token.expiresAt).isAfter(now.plus(23, ChronoUnit.HOURS))  // ~ +24ч (окно ±1ч)
        assertThat(token.expiresAt).isBefore(now.plus(25, ChronoUnit.HOURS))
    }

    @Test
    fun `регистрация - fullName опционален, пустое имя не сохраняется`() {
        val email = "noname-${UUID.randomUUID()}@example.com"
        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", email)
                .param("password", "supersecret1")
                .param("passwordConfirm", "supersecret1")
                .param("consent", "true")
        ).andExpect(status().is3xxRedirection())

        val user = userRepository.findByEmail(email)
        assertThat(user).isNotNull()
        assertThat(user!!.fullName).isNull()
    }

    @Test
    fun `регистрация - дубль email отклоняется с ошибкой поля email`() {
        val email = "dup-${UUID.randomUUID()}@example.com"
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode("supersecret1")
                consentGivenAt = Instant.now()
            }
        )
        val countBefore = userRepository.count()

        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", email)
                .param("password", "supersecret1")
                .param("passwordConfirm", "supersecret1")
                .param("consent", "true")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/register"))
            .andExpect(model().attributeHasFieldErrors("form", "email"))

        assertThat(userRepository.count()).isEqualTo(countBefore) // второй не создан
    }

    @Test
    fun `регистрация - невалидный email отклоняется`() {
        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", "не-корректный-email")
                .param("password", "supersecret1")
                .param("passwordConfirm", "supersecret1")
                .param("consent", "true")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/register"))
            .andExpect(model().attributeHasFieldErrors("form", "email"))
    }

    @Test
    fun `регистрация - короткий пароль меньше 8 символов отклоняется`() {
        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", "short-${UUID.randomUUID()}@example.com")
                .param("password", "short")
                .param("passwordConfirm", "short")
                .param("consent", "true")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/register"))
            .andExpect(model().attributeHasFieldErrors("form", "password"))
    }

    @Test
    fun `регистрация - отсутствие пароля отклоняется`() {
        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", "nopass-${UUID.randomUUID()}@example.com")
                .param("password", "")
                .param("passwordConfirm", "")
                .param("consent", "true")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/register"))
            .andExpect(model().attributeHasFieldErrors("form", "password"))
    }

    @Test
    fun `регистрация - consent false отклоняется с сообщением о согласии ПДн`() {
        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", "noconsent-${UUID.randomUUID()}@example.com")
                .param("password", "supersecret1")
                .param("passwordConfirm", "supersecret1")
                // consent НЕ передан (= false)
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/register"))
            .andExpect(model().attributeHasFieldErrors("form", "consent"))
            .andExpect(content().string(containsString("Необходимо согласие на обработку ПДн")))

        // никто не создан
        assertThat(userRepository.count()).isZero()
    }

    @Test
    fun `регистрация - несовпадение паролей отклоняется с ошибкой passwordConfirm`() {
        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", "mismatch-${UUID.randomUUID()}@example.com")
                .param("password", "supersecret1")
                .param("passwordConfirm", "другой-пароль")
                .param("consent", "true")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/register"))
            .andExpect(model().attributeHasFieldErrors("form", "passwordConfirm"))
    }

    @Test
    fun `регистрация - пароль длиннее 72 байт (кириллица) отклоняется с ошибкой поля, а не 500`() {
        // M2: 37 кириллических символов = 74 байта UTF-8 > лимита BCrypt (72 байта).
        // @Size считает СИМВОЛЫ, поэтому байтовую длину проверяет контроллер.
        val password = "я".repeat(37)
        assertThat(password.toByteArray(StandardCharsets.UTF_8)).hasSize(74)

        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", "longpw-${UUID.randomUUID()}@example.com")
                .param("password", password)
                .param("passwordConfirm", password)
                .param("consent", "true")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/register"))
            .andExpect(model().attributeHasFieldErrors("form", "password"))

        assertThat(userRepository.count()).isZero() // никто не создан
    }

    @Test
    fun `регистрация - email нормализуется, хранится lowercase`() {
        val email = "User@Example.COM"
        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", email)
                .param("password", "supersecret1")
                .param("passwordConfirm", "supersecret1")
                .param("consent", "true")
        )
            .andExpect(status().is3xxRedirection())

        assertThat(userRepository.findByEmail("user@example.com")).isNotNull()
        assertThat(userRepository.findByEmail(email)).isNull() // исходный регистр не хранится
    }

    @Test
    fun `регистрация - дубль email другим регистром отклоняется`() {
        val email = "mixed-${UUID.randomUUID()}@example.com"
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode("supersecret1")
                consentGivenAt = Instant.now()
            }
        )

        mockMvc.perform(
            post("/register")
                .with(csrf())
                .param("email", email.uppercase()) // тот же email, другой регистр
                .param("password", "supersecret1")
                .param("passwordConfirm", "supersecret1")
                .param("consent", "true")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/register"))
            .andExpect(model().attributeHasFieldErrors("form", "email"))

        assertThat(userRepository.count()).isEqualTo(1) // второй не создан
    }

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
