package com.birthday.app.user

import com.birthday.app.user.repository.AuthTokenRepository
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
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.util.UUID

/**
 * Интеграционные тесты управления аккаунтом в профиле (M10.2):
 * - смена имени (сохранение + отображение);
 * - смена email: текущий пароль обязателен; новый email не верифицирован, письмо уходит
 *   НА НОВЫЙ адрес, старые EMAIL_VERIFY-токены гасятся; все сессии гасятся (email —
 *   идентичность логина) → /login?email-changed; неверный текущий пароль / дубль /
 *   совпадение с текущим — ошибки полей, состояние не меняется;
 * - смена пароля: остальные сессии гасятся, ТЕКУЩАЯ сохраняется; неверный текущий пароль /
 *   короткий пароль / несовпадение — ошибки полей;
 * - удаление аккаунта с подтверждением паролем: верный → удаление, неверный → ошибка поля;
 * - регрессия: GET /profile рендерится с формами управления.
 *
 * Тест-двойник [RecordingEmailSender] (@Primary, из [RegisterVerifyE2ETest]) захватывает
 * ссылки верификации. Лимиты register/login занижены не нужны — повышены (много регистраций
 * на общий IP MockMvc в пределах minute-окна).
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
class ProfileManagementTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var authTokenRepository: AuthTokenRepository
    @Autowired private lateinit var recording: RecordingEmailSender

    @TestConfiguration
    class Config {
        @Bean @Primary fun recordingEmailSender(): RecordingEmailSender = RecordingEmailSender()
    }

    @BeforeEach
    fun cleanDb() {
        recording.verificationLinks.clear()
        authTokenRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Смена имени
    // ------------------------------------------------------------------

    @Test
    fun `смена имени — сохраняется и отображается в профиле`() {
        val email = "name-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.91.0.1")
        val session = login(email, PASSWORD)
        mockMvc.perform(get("/profile").session(session)).andExpect(status().isOk())

        mockMvc.perform(post("/profile/name").session(session).with(csrf()).param("fullName", "Новое Имя"))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/profile"))

        assertThat(userRepository.findByEmail(email)!!.fullName).isEqualTo("Новое Имя")
        mockMvc.perform(get("/profile").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Новое Имя")))
    }

    // ------------------------------------------------------------------
    // Смена email
    // ------------------------------------------------------------------

    @Test
    fun `смена email — новый email не верифицирован, письмо на новый адрес, старые токены погашены`() {
        val ip = "10.91.0.2"
        val email = "old-${UUID.randomUUID().toString().take(8)}@example.com"
        val newEmail = "new-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, ip)
        val oldToken = recording.verificationLinks.last().second.substringAfter("token=")
        val session = login(email, PASSWORD)
        recording.verificationLinks.clear()

        mockMvc.perform(
            post("/profile/email").session(session).with(csrf())
                .param("newEmail", newEmail).param("currentPassword", PASSWORD),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?email-changed"))

        // Email в БД изменён (нормализация), верификация сброшена.
        val user = userRepository.findByEmail(newEmail)
        assertThat(user).isNotNull
        assertThat(user!!.emailVerified).isFalse()
        assertThat(userRepository.findByEmail(email)).isNull()

        // Письмо ушло НА НОВЫЙ адрес; старый токен погашен, новый валиден.
        assertThat(recording.verificationLinks).hasSize(1)
        assertThat(recording.verificationLinks.last().first).isEqualTo(newEmail)
        val newToken = recording.verificationLinks.last().second.substringAfter("token=")
        assertThat(newToken).isNotEqualTo(oldToken)

        mockMvc.perform(get("/verify-email").param("token", oldToken))
            .andExpect(model().attribute("success", false))
        mockMvc.perform(get("/verify-email").param("token", newToken))
            .andExpect(model().attribute("success", true))

        // Сессии погашены (email — идентичность логина): текущая тоже.
        assertThat(session.isInvalid).isTrue()
    }

    @Test
    fun `смена email — неверный текущий пароль — ошибка поля, состояние не меняется`() {
        val email = "badpass-${UUID.randomUUID().toString().take(8)}@example.com"
        val newEmail = "badpass-new-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.91.0.3")
        val session = login(email, PASSWORD)
        recording.verificationLinks.clear()

        mockMvc.perform(
            post("/profile/email").session(session).with(csrf())
                .param("newEmail", newEmail).param("currentPassword", "wrong-password"),
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("emailForm", "currentPassword"))

        assertThat(userRepository.findByEmail(email)).isNotNull
        assertThat(userRepository.findByEmail(newEmail)).isNull()
        assertThat(recording.verificationLinks).isEmpty()
        // Сессия жива (отказ не должен ронять авторизацию).
        assertThat(session.isInvalid).isFalse()
    }

    @Test
    fun `смена email — дубль существующего email — ошибка поля newEmail`() {
        val email1 = "dup1-${UUID.randomUUID().toString().take(8)}@example.com"
        val email2 = "dup2-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email1, "10.91.0.4")
        register(email2, "10.91.0.4")
        val session = login(email1, PASSWORD)
        recording.verificationLinks.clear()

        mockMvc.perform(
            post("/profile/email").session(session).with(csrf())
                .param("newEmail", email2).param("currentPassword", PASSWORD),
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("emailForm", "newEmail"))

        // Состояние не изменилось: email1 на месте, письмо не ушло, сессия жива.
        assertThat(userRepository.findByEmail(email1)).isNotNull
        assertThat(recording.verificationLinks).isEmpty()
        assertThat(session.isInvalid).isFalse()
    }

    @Test
    fun `смена email — новый email совпадает с текущим — ошибка поля newEmail`() {
        val email = "same-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.91.0.5")
        val session = login(email, PASSWORD)
        recording.verificationLinks.clear()

        mockMvc.perform(
            post("/profile/email").session(session).with(csrf())
                .param("newEmail", email).param("currentPassword", PASSWORD),
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("emailForm", "newEmail"))
        assertThat(recording.verificationLinks).isEmpty()
        assertThat(session.isInvalid).isFalse()
    }

    // ------------------------------------------------------------------
    // Смена пароля
    // ------------------------------------------------------------------

    @Test
    fun `смена пароля — остальные сессии погашены, текущая жива`() {
        val email = "pw-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.91.0.6")
        val sessionA = login(email, PASSWORD)
        val sessionB = login(email, PASSWORD)
        // Аутентифицированные запросы — трекинг-фильтр регистрирует обе сессии в реестре.
        mockMvc.perform(get("/profile").session(sessionA)).andExpect(status().isOk())
        mockMvc.perform(get("/profile").session(sessionB)).andExpect(status().isOk())

        mockMvc.perform(
            post("/profile/password").session(sessionA).with(csrf())
                .param("currentPassword", PASSWORD)
                .param("newPassword", NEW_PASSWORD)
                .param("newPasswordConfirm", NEW_PASSWORD),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/profile"))

        // Другая сессия погашена; ТЕКУЩАЯ (sessionA) — жива.
        assertThat(sessionB.isInvalid).isTrue()
        assertThat(sessionA.isInvalid).isFalse()
        mockMvc.perform(get("/profile").session(sessionA)).andExpect(status().isOk())

        // Старый пароль больше не работает, новый — вход создаёт новую сессию.
        mockMvc.perform(post("/login").with(csrf()).param("username", email).param("password", PASSWORD))
            .andExpect(redirectedUrl("/login?error"))
        val newSession = login(email, NEW_PASSWORD)
        mockMvc.perform(get("/profile").session(newSession)).andExpect(status().isOk())
    }

    @Test
    fun `смена пароля — неверный текущий пароль — ошибка поля, сессия жива`() {
        val email = "pwbad-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.91.0.7")
        val session = login(email, PASSWORD)
        mockMvc.perform(get("/profile").session(session)).andExpect(status().isOk())

        mockMvc.perform(
            post("/profile/password").session(session).with(csrf())
                .param("currentPassword", "wrong-password")
                .param("newPassword", NEW_PASSWORD)
                .param("newPasswordConfirm", NEW_PASSWORD),
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("passwordForm", "currentPassword"))

        // Пароль не изменён: вход со СТАРЫМ паролем работает.
        val relogin = login(email, PASSWORD)
        mockMvc.perform(get("/profile").session(relogin)).andExpect(status().isOk())
        assertThat(session.isInvalid).isFalse()
    }

    @Test
    fun `смена пароля — короткий новый пароль — ошибка поля newPassword`() {
        val email = "pwshort-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.91.0.8")
        val session = login(email, PASSWORD)
        mockMvc.perform(get("/profile").session(session)).andExpect(status().isOk())

        mockMvc.perform(
            post("/profile/password").session(session).with(csrf())
                .param("currentPassword", PASSWORD)
                .param("newPassword", "short1")
                .param("newPasswordConfirm", "short1"),
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("passwordForm", "newPassword"))
    }

    @Test
    fun `смена пароля — пароли не совпадают — ошибка поля newPasswordConfirm`() {
        val email = "pwmismatch-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.91.0.9")
        val session = login(email, PASSWORD)
        mockMvc.perform(get("/profile").session(session)).andExpect(status().isOk())

        mockMvc.perform(
            post("/profile/password").session(session).with(csrf())
                .param("currentPassword", PASSWORD)
                .param("newPassword", NEW_PASSWORD)
                .param("newPasswordConfirm", "another-password"),
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("passwordForm", "newPasswordConfirm"))
    }

    // ------------------------------------------------------------------
    // Удаление аккаунта с подтверждением паролем
    // ------------------------------------------------------------------

    @Test
    fun `удаление аккаунта — верный пароль — учётка удалена, сессия погашена`() {
        val email = "delok-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.91.0.10")
        val session = login(email, PASSWORD)
        mockMvc.perform(get("/profile").session(session)).andExpect(status().isOk())

        mockMvc.perform(post("/profile/delete").session(session).with(csrf()).param("password", PASSWORD))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?account-deleted"))

        assertThat(userRepository.findByEmail(email)).isNull()
        assertThat(session.isInvalid).isTrue()
    }

    @Test
    fun `удаление аккаунта — неверный пароль — ошибка поля, аккаунт и сессия живы`() {
        val email = "delbad-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.91.0.11")
        val session = login(email, PASSWORD)
        mockMvc.perform(get("/profile").session(session)).andExpect(status().isOk())

        mockMvc.perform(post("/profile/delete").session(session).with(csrf()).param("password", "wrong-password"))
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("deleteForm", "password"))

        assertThat(userRepository.findByEmail(email)).isNotNull
        assertThat(session.isInvalid).isFalse()
    }

    // ------------------------------------------------------------------
    // Регрессия: страница профиля
    // ------------------------------------------------------------------

    @Test
    fun `GET profile рендерится — формы управления аккаунтом на месте`() {
        val email = "render-${UUID.randomUUID().toString().take(8)}@example.com"
        register(email, "10.91.0.12")
        val session = login(email, PASSWORD)

        mockMvc.perform(get("/profile").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Сохранить имя")))
            .andExpect(content().string(containsString("Смена email")))
            .andExpect(content().string(containsString("Смена пароля")))
            .andExpect(content().string(containsString("Удалить аккаунт")))
    }

    // ------------------------------------------------------------------
    // Helpers (паттерны EmailResendTest / AccountDeletionTest)
    // ------------------------------------------------------------------

    private fun register(email: String, ip: String) {
        mockMvc.perform(
            post("/register").with(csrf()).with(ipProcessor(ip))
                .param("email", email).param("password", PASSWORD).param("passwordConfirm", PASSWORD).param("consent", "true")
        ).andExpect(status().is3xxRedirection())
    }

    private fun login(email: String, password: String): MockHttpSession {
        val result = mockMvc.perform(
            post("/login").with(csrf()).param("username", email).param("password", password)
        ).andExpect(status().is3xxRedirection()).andReturn()
        return result.request.getSession(false) as MockHttpSession
    }

    private fun ipProcessor(ip: String): RequestPostProcessor =
        RequestPostProcessor { request -> request.remoteAddr = ip; request }

    companion object {
        const val PASSWORD = "supersecret1"
        const val NEW_PASSWORD = "newsecret2"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
