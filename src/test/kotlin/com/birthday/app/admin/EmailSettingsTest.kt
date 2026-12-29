package com.birthday.app.admin

import com.birthday.app.admin.dto.EmailSettingsForm
import com.birthday.app.admin.repository.AppSettingRepository
import com.birthday.app.admin.service.IntegrationSettingsService
import com.birthday.app.notification.NotificationContent
import com.birthday.app.notification.SendResult
import com.birthday.app.notification.delivery.NotificationDelivery
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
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
import java.util.UUID
import javax.sql.DataSource

/**
 * Интеграционные тесты настроек email-интеграции (`/admin/email`, только супер-админ):
 * - write-only пароль: не рендерится на GET и при перерисовке после ошибок, пустое поле
 *   при сохранении = «без изменения»;
 * - шифрование at-rest (raw JDBC: `value_encrypted` — шифртекст `ENC:v1:`, plaintext отсутствует);
 * - аудит изменений (updated_at/updated_by);
 * - тестовое письмо через штатный канал (stub — flash success);
 * - перекрытие env БД-настройками (provider=smtp в БД при env=stub → доставка идёт в реальную
 *   SMTP-отправку, а не в заглушку);
 * - валидация (smtp без хоста, невалидный порт, starttls+ssl одновременно) → ошибки полей;
 * - права: не-супер-админ → 403.
 *
 * Паттерн — как WorkspaceSettingsTest: реальный PostgreSQL (Testcontainers), MockMvc, логин
 * через POST /login → серверная сессия. Ключ шифрования задан в тестовом application.yml —
 * шифрование ВКЛЮЧЕНО во всех тест-контекстах.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class EmailSettingsTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var appSettingRepository: AppSettingRepository

    @Autowired
    private lateinit var settingsService: IntegrationSettingsService

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @Autowired
    private lateinit var delivery: NotificationDelivery

    @Autowired
    private lateinit var dataSource: DataSource

    private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun cleanDb() {
        jdbc = JdbcTemplate(dataSource)
        appSettingRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    @AfterEach
    fun cleanSettings() {
        // Настройки не должны протекать между тестами этого класса (общая БД контекста)
        appSettingRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // GET: рендер и write-only секреты
    // ------------------------------------------------------------------

    @Test
    fun `GET - форма предзаполнена эффективными настройками, пароль не рендерится`() {
        val superadmin = createSuperadmin()
        val session = login(superadmin.email)
        settingsService.saveEmail(
            EmailSettingsForm(
                provider = "smtp",
                host = "smtp.test.local",
                port = 587,
                username = "mailer",
                password = SECRET_PASSWORD,
                from = "noreply@test.local",
                starttls = true,
                ssl = false,
            ),
            actorEmail = superadmin.email,
        )

        mockMvc.perform(get("/admin/email").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/email"))
            .andExpect(model().attributeExists("form"))
            .andExpect(content().string(Matchers.containsString("smtp.test.local")))
            // Пароль (секрет) НЕ рендерится в HTML — write-only
            .andExpect(content().string(Matchers.not(Matchers.containsString(SECRET_PASSWORD))))
    }

    // ------------------------------------------------------------------
    // POST: сохранение, шифрование at-rest, write-only, аудит
    // ------------------------------------------------------------------

    @Test
    fun `POST - сохранение настроек, секрет шифруется at-rest, аудит updated_by`() {
        val superadmin = createSuperadmin()
        val session = login(superadmin.email)

        mockMvc.perform(
            post("/admin/email").with(csrf()).session(session)
                .param("provider", "smtp")
                .param("host", "smtp.test.local")
                .param("port", "465")
                .param("username", "mailer")
                .param("password", SECRET_PASSWORD)
                .param("from", "noreply@test.local")
                .param("starttls", "false")
                .param("ssl", "true"),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/admin/email"))

        // At-rest: значение шифртекстом (ENC:v1:), plaintext в БД отсутствует
        val stored = storedValue("email.password")!!
        assertThat(stored).startsWith("ENC:v1:")
        assertThat(stored).doesNotContain(SECRET_PASSWORD)

        // Round-trip: расшифрованное значение доступно сервису; остальные поля прочитаны
        val eff = settingsService.email()
        assertThat(eff.provider).isEqualTo("smtp")
        assertThat(eff.host).isEqualTo("smtp.test.local")
        assertThat(eff.port).isEqualTo(465)
        assertThat(eff.username).isEqualTo("mailer")
        assertThat(eff.password).isEqualTo(SECRET_PASSWORD)
        assertThat(eff.from).isEqualTo("noreply@test.local")
        assertThat(eff.starttls).isFalse()
        assertThat(eff.ssl).isTrue()

        // Аудит: кто и когда менял (значения секретов в аудит-полях не заносятся)
        val audit = jdbc.queryForMap(
            "SELECT updated_by, updated_at FROM app_settings WHERE key = 'email.provider'",
        )
        assertThat(audit["updated_by"]).isEqualTo(superadmin.email)
        assertThat(audit["updated_at"]).isNotNull()
    }

    @Test
    fun `POST - пустой пароль не заменяет сохранённый (write-only без изменения)`() {
        val superadmin = createSuperadmin()
        val session = login(superadmin.email)
        settingsService.saveEmail(
            EmailSettingsForm(provider = "smtp", host = "smtp.test.local", port = 587, password = SECRET_PASSWORD),
            actorEmail = superadmin.email,
        )
        val storedBefore = storedValue("email.password")

        // Сохранение с пустым паролем — остальные поля меняются, пароль остаётся прежним
        mockMvc.perform(
            post("/admin/email").with(csrf()).session(session)
                .param("provider", "smtp")
                .param("host", "smtp2.test.local")
                .param("port", "587")
                .param("username", "mailer")
                .param("password", "")
                .param("from", ""),
        ).andExpect(status().is3xxRedirection())

        assertThat(storedValue("email.password")).isEqualTo(storedBefore)
        assertThat(settingsService.email().password).isEqualTo(SECRET_PASSWORD)
        assertThat(settingsService.email().host).isEqualTo("smtp2.test.local")
    }

    // ------------------------------------------------------------------
    // Валидация
    // ------------------------------------------------------------------

    @Test
    fun `валидация - smtp без хоста и невалидный порт → ошибки полей, пароль не рендерится`() {
        val session = login(createSuperadmin().email)

        mockMvc.perform(
            post("/admin/email").with(csrf()).session(session)
                .param("provider", "smtp")
                .param("host", "")
                .param("port", "0")
                .param("password", SECRET_PASSWORD),
        )
            .andExpect(status().isOk())
            .andExpect(view().name("admin/email"))
            .andExpect(model().attributeHasErrors("form"))
            .andExpect(model().attributeHasFieldErrors("form", "host", "port"))
            // Write-only: даже при перерисовке после ошибок пароль не попадает в HTML
            .andExpect(content().string(Matchers.not(Matchers.containsString(SECRET_PASSWORD))))
    }

    @Test
    fun `валидация - starttls и ssl одновременно → ошибка поля ssl`() {
        val session = login(createSuperadmin().email)

        mockMvc.perform(
            post("/admin/email").with(csrf()).session(session)
                .param("provider", "smtp")
                .param("host", "smtp.test.local")
                .param("port", "587")
                .param("starttls", "on")
                .param("ssl", "on"),
        )
            .andExpect(status().isOk())
            .andExpect(view().name("admin/email"))
            .andExpect(model().attributeHasFieldErrors("form", "ssl"))
    }

    // ------------------------------------------------------------------
    // Тестовое письмо и перекрытие env
    // ------------------------------------------------------------------

    @Test
    fun `тестовое письмо при stub-провайдере - flash success, реальной отправки нет`() {
        val session = login(createSuperadmin().email)
        // БД пуста → эффективный провайдер = env (stub)

        mockMvc.perform(post("/admin/email/test").with(csrf()).session(session))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/admin/email"))

        // Flash показывается на целевой странице (паттерн проекта: POST → redirect → GET)
        mockMvc.perform(get("/admin/email").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(Matchers.containsString("заглушкой")))
    }

    @Test
    fun `перекрытие env - БД provider=smtp при env=stub → доставка идёт в реальную SMTP-отправку`() {
        settingsService.saveEmail(
            EmailSettingsForm(provider = "smtp", host = "127.0.0.1", port = 1, username = "u", password = "p"),
            actorEmail = "admin@test.local",
        )
        assertThat(settingsService.email().provider).isEqualTo("smtp")

        // env-провайдер — stub (активен StubNotificationDelivery), но БД-настройка
        // переопределяет: доставка пытается реальную SMTP-отправку (порт 1 — connection
        // refused) вместо заглушечного Success("stub").
        val result = delivery.send("test@example.com", NotificationContent(subject = null, text = "test"))
        assertThat(result).isInstanceOf(SendResult.Error::class.java)
    }

    @Test
    fun `перекрытие env - пустая БД → значения env (provider=stub)` () {
        // БД пуста: эффективные настройки = env-значения (тестовый контекст: provider=stub)
        val eff = settingsService.email()
        assertThat(eff.provider).isEqualTo("stub")
        assertThat(eff.host).isEmpty()
    }

    // ------------------------------------------------------------------
    // Права
    // ------------------------------------------------------------------

    @Test
    fun `не-супер-админ получает 403 на GET и POST настроек email`() {
        val ordinary = createUser()
        val session = login(ordinary.email)

        mockMvc.perform(get("/admin/email").session(session))
            .andExpect(status().isForbidden())
        mockMvc.perform(
            post("/admin/email").with(csrf()).session(session)
                .param("provider", "smtp"),
        ).andExpect(status().isForbidden())
        // Не-супер-админ не может и тестовое письмо запустить
        mockMvc.perform(post("/admin/email/test").with(csrf()).session(session))
            .andExpect(status().isForbidden())
    }

    // ------------------------------------------------------------------
    // Хелперы
    // ------------------------------------------------------------------

    /** Значение настройки «как в БД» (raw JDBC — минует JPA-конвертер расшифровки). */
    private fun storedValue(key: String): String? =
        jdbc.queryForList("SELECT value_encrypted FROM app_settings WHERE key = ?", String::class.java, key)
            .firstOrNull()

    private fun createSuperadmin(): User = createUser(superadmin = true)

    private fun createUser(superadmin: Boolean = false): User {
        val email = "user-${UUID.randomUUID().toString().take(8)}@example.com"
        return userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = true
                consentGivenAt = Instant.now()
                isSuperadmin = superadmin
            },
        )
    }

    private fun login(email: String): MockHttpSession {
        val result = mockMvc.perform(
            post("/login").with(csrf())
                .param("username", email)
                .param("password", PASSWORD),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
            .andReturn()
        return result.request.getSession(false) as MockHttpSession
    }

    companion object {
        private const val PASSWORD = "password123"
        private const val SECRET_PASSWORD = "secret-smtp-pw-0123456789"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
