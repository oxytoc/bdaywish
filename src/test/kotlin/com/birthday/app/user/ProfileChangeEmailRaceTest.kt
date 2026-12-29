package com.birthday.app.user

import com.birthday.app.user.model.AuthToken
import com.birthday.app.user.model.AuthTokenType
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.AuthTokenRepository
import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.AuthTokenCodec
import com.birthday.app.user.service.UserService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Интеграционный тест гонки «параллельная регистрация того же email между existsByEmail
 * и коммитом» при смене email в профиле: приманка-репозиторий бросает
 * `DataIntegrityViolationException` на `flush()`.
 *
 * Проверяемый инвариант: `userService.changeEmail` флашит UPDATE users.email ЯВНО, ДО
 * побочных эффектов — при отклонении дубля письмом и инвалидацией сессий быть НЕ должно:
 * - из-под `@Transactional` уходит `DataIntegrityViolationException` (её контроллер
 *   превращает в ошибку поля `newEmail`);
 * - письмо верификации НЕ отправлено (outbox/RecordingEmailSender пуст);
 * - сессия пользователя НЕ погашена (in-memory инвалидация не откатывается — поэтому
 *   порядок «flush → письмо → инвалидация» критичен);
 * - транзакция откатилась: email не сменился, старый EMAIL_VERIFY-токен не погашен.
 *
 * Приманка объявляется только здесь (отдельный контекст), чтобы не влиять на остальные
 * тесты профиля: все остальные методы репозитория делегируются настоящему бину
 * (паттерн [com.birthday.app.tenant.WorkspaceJoinRaceTest]).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class ProfileChangeEmailRaceTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var userService: UserService
    @Autowired private lateinit var passwordEncoder: PasswordEncoder

    /** Приманка: делегирует настоящему репозиторию, кроме `flush` при [BaitUserRepository.rejectFlush]. */
    @Autowired private lateinit var baitRepository: BaitUserRepository
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var authTokenRepository: AuthTokenRepository
    @Autowired private lateinit var recording: RecordingEmailSender

    @TestConfiguration
    class BaitConfig {

        @Bean @Primary fun recordingEmailSender(): RecordingEmailSender = RecordingEmailSender()

        @Bean
        @Primary
        fun baitUserRepository(
            @Qualifier("userRepository") real: UserRepository,
        ): BaitUserRepository = BaitUserRepository(real)
    }

    /**
     * Приманка гонки: `flush` бросает `DataIntegrityViolationException` — как если бы
     * параллельная транзакция успела закоммитить такой же `users.email` между
     * `existsByEmail` и коммитом смены email. Остальные методы делегируются настоящему
     * репозиторию.
     */
    class BaitUserRepository(
        private val real: UserRepository,
    ) : UserRepository by real {

        /** true — имитировать отклонённый flush (дубль UNIQUE users.email); false — всё по-настоящему. */
        var rejectFlush: Boolean = false

        override fun flush() {
            if (rejectFlush) {
                throw DataIntegrityViolationException(
                    "duplicate key value violates unique constraint \"users_email_key\"",
                )
            }
            real.flush()
        }
    }

    @BeforeEach
    fun cleanDb() {
        baitRepository.rejectFlush = false
        recording.verificationLinks.clear()
        authTokenRepository.deleteAll()
        userRepository.deleteAll()
    }

    @Test
    fun `гонка UNIQUE на смене email — flush падает ДО письма и инвалидации сессий`() {
        val user = createUser()
        createEmailVerifyToken(user.id!!)
        val session = login(user.email)
        // Аутентифицированный запрос — трекинг-фильтр регистрирует сессию в реестре.
        mockMvc.perform(get("/profile").session(session)).andExpect(status().isOk())

        val takenEmail = "taken-${UUID.randomUUID().toString().take(8)}@example.com"
        baitRepository.rejectFlush = true
        recording.verificationLinks.clear()

        // assertThrows падает и на UnexpectedRollbackException — успех означает, что из-под
        // @Transactional ушло именно DataIntegrityViolationException (ветка контроллера
        // «ошибка поля newEmail»).
        assertThrows(DataIntegrityViolationException::class.java) {
            userService.changeEmail(user.id!!, takenEmail, PASSWORD)
        }

        // Письмо НЕ отправлено (flush упал до resendForUnverified/issueEmailVerifyToken).
        assertThat(recording.verificationLinks).isEmpty()
        // Сессия НЕ погашена (invalidateAllForUser не состоялся) — и следующая страница работает.
        assertThat(session.isInvalid).isFalse()
        mockMvc.perform(get("/profile").session(session)).andExpect(status().isOk())

        // Транзакция откатилась: email не сменился, верификация не сброшена, «занятый» адрес свободен.
        val dbUser = userRepository.findByEmail(user.email)
        assertThat(dbUser).isNotNull
        assertThat(dbUser!!.emailVerified).isFalse()
        assertThat(userRepository.findByEmail(takenEmail)).isNull()

        // Старый EMAIL_VERIFY-токен не погашен и не дублирован новым.
        val tokens = authTokenRepository.findByUserIdAndType(user.id!!, AuthTokenType.EMAIL_VERIFY)
        assertThat(tokens).hasSize(1)
        assertThat(tokens.single().usedAt).isNull()
    }

    // ------------------------------------------------------------------
    // Helpers (паттерны ProfileManagementTest / WorkspaceJoinRaceTest)
    // ------------------------------------------------------------------

    private fun createUser(): User =
        userRepository.saveAndFlush(
            User().apply {
                email = "race-${UUID.randomUUID().toString().take(8)}@example.com"
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = false
                consentGivenAt = Instant.now()
            }
        )

    private fun createEmailVerifyToken(userId: Long) {
        val rawToken = AuthTokenCodec.newRawToken()
        authTokenRepository.saveAndFlush(
            AuthToken().apply {
                this.userId = userId
                type = AuthTokenType.EMAIL_VERIFY
                tokenHash = AuthTokenCodec.hash(rawToken)
                expiresAt = Instant.now().plus(UserService.VERIFY_TOKEN_TTL_HOURS, ChronoUnit.HOURS)
            }
        )
    }

    private fun login(email: String): MockHttpSession {
        val result = mockMvc.perform(
            post("/login").with(csrf()).param("username", email).param("password", PASSWORD)
        ).andExpect(status().is3xxRedirection()).andReturn()
        return result.request.getSession(false) as MockHttpSession
    }

    companion object {
        const val PASSWORD = "supersecret1"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
