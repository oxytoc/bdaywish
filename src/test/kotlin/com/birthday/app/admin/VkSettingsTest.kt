package com.birthday.app.admin

import com.birthday.app.admin.dto.VkSettingsForm
import com.birthday.app.admin.repository.AppSettingRepository
import com.birthday.app.admin.service.IntegrationSettingsService
import com.birthday.app.notification.NotificationContent
import com.birthday.app.notification.NotificationRecipient
import com.birthday.app.notification.SendResult
import com.birthday.app.notification.VkNotificationChannel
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
import java.util.UUID
import javax.sql.DataSource

/**
 * Интеграционные тесты настроек VK-интеграции (`/admin/vk`, только супер-админ):
 * - write-only токен сообщества: не рендерится на GET и при перерисовке после ошибок,
 *   пустое поле при сохранении = «без изменения»;
 * - шифрование at-rest (raw JDBC: `value_encrypted` — шифртекст `ENC:v1:`, plaintext отсутствует);
 * - валидация api-version (формат major.minor) → ошибка поля;
 * - тестовое сообщение через штатный VK-канал (пустой токен — заглушка, flash success);
 * - перекрытие env БД-настройками (токен в БД при пустом env → канал идёт в реальную
 *   VK-отправку, а не в заглушку);
 * - права: не-супер-админ → 403.
 *
 * Паттерн — как WorkspaceSettingsTest: реальный PostgreSQL (Testcontainers), MockMvc, логин
 * через POST /login → серверная сессия. Ключ шифрования задан в тестовом application.yml —
 * шифрование ВКЛЮЧЕНО во всех тест-контекстах.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        // Закрытый порт вместо реального api.vk.com: проверка реальной VK-отправки
        // детерминированна (мгновенный connection refused → SendResult.Error),
        // без сетевых зависимостей и «чёрных дыр»/каптив-порталов.
        "vk.api-url=http://127.0.0.1:1",
    ],
)
class VkSettingsTest {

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
    private lateinit var vkNotificationChannel: VkNotificationChannel

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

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
    // GET: рендер и write-only токен
    // ------------------------------------------------------------------

    @Test
    fun `GET - форма предзаполнена, токен не рендерится`() {
        val session = login(createSuperadmin().email)
        settingsService.saveVk(
            VkSettingsForm(token = SECRET_TOKEN, apiVersion = "5.199"),
            actorEmail = "admin@test.local",
        )

        mockMvc.perform(get("/admin/vk").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/vk"))
            .andExpect(model().attributeExists("form"))
            // Токен (секрет) НЕ рендерится в HTML — write-only
            .andExpect(content().string(Matchers.not(Matchers.containsString(SECRET_TOKEN))))
    }

    // ------------------------------------------------------------------
    // POST: сохранение, шифрование at-rest, write-only
    // ------------------------------------------------------------------

    @Test
    fun `POST - сохранение настроек, токен шифруется at-rest`() {
        val superadmin = createSuperadmin()
        val session = login(superadmin.email)

        mockMvc.perform(
            post("/admin/vk").with(csrf()).session(session)
                .param("token", SECRET_TOKEN)
                .param("apiVersion", "5.132"),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/admin/vk"))

        // At-rest: шифртекст (ENC:v1:), plaintext в БД отсутствует
        val stored = storedValue("vk.token")!!
        assertThat(stored).startsWith("ENC:v1:")
        assertThat(stored).doesNotContain(SECRET_TOKEN)

        // Round-trip + аудит
        assertThat(settingsService.vk().token).isEqualTo(SECRET_TOKEN)
        assertThat(settingsService.vk().apiVersion).isEqualTo("5.132")
        val audit = jdbc.queryForMap(
            "SELECT updated_by, updated_at FROM app_settings WHERE key = 'vk.token'",
        )
        assertThat(audit["updated_by"]).isEqualTo(superadmin.email)
        assertThat(audit["updated_at"]).isNotNull()
    }

    @Test
    fun `POST - пустой токен не заменяет сохранённый (write-only без изменения)`() {
        val superadmin = createSuperadmin()
        val session = login(superadmin.email)
        settingsService.saveVk(VkSettingsForm(token = SECRET_TOKEN, apiVersion = "5.199"), actorEmail = superadmin.email)
        val storedBefore = storedValue("vk.token")

        mockMvc.perform(
            post("/admin/vk").with(csrf()).session(session)
                .param("token", "")
                .param("apiVersion", "5.132"),
        ).andExpect(status().is3xxRedirection())

        assertThat(storedValue("vk.token")).isEqualTo(storedBefore)
        assertThat(settingsService.vk().token).isEqualTo(SECRET_TOKEN)
        assertThat(settingsService.vk().apiVersion).isEqualTo("5.132")
    }

    // ------------------------------------------------------------------
    // Валидация
    // ------------------------------------------------------------------

    @Test
    fun `валидация - невалидная api-version → ошибка поля, токен не рендерится`() {
        val session = login(createSuperadmin().email)

        mockMvc.perform(
            post("/admin/vk").with(csrf()).session(session)
                .param("token", SECRET_TOKEN)
                .param("apiVersion", "не-версия"),
        )
            .andExpect(status().isOk())
            .andExpect(view().name("admin/vk"))
            .andExpect(model().attributeHasErrors("form"))
            .andExpect(model().attributeHasFieldErrors("form", "apiVersion"))
            // Write-only: даже при перерисовке после ошибок токен не попадает в HTML
            .andExpect(content().string(Matchers.not(Matchers.containsString(SECRET_TOKEN))))
    }

    // ------------------------------------------------------------------
    // Тестовое сообщение и перекрытие env
    // ------------------------------------------------------------------

    @Test
    fun `тестовое сообщение при пустом токене - заглушка, flash success`() {
        val session = login(createSuperadmin().email)
        // БД пуста, env-токен пуст → эффективный токен пуст (заглушка)

        mockMvc.perform(
            post("/admin/vk/test").with(csrf()).session(session)
                .param("vkUserId", "123456"),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/admin/vk"))

        mockMvc.perform(get("/admin/vk").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(Matchers.containsString("заглушкой")))
    }

    @Test
    fun `тестовое сообщение с невалидным VK ID - flash error`() {
        val session = login(createSuperadmin().email)

        mockMvc.perform(
            post("/admin/vk/test").with(csrf()).session(session)
                .param("vkUserId", "abc"),
        )
            .andExpect(status().is3xxRedirection())

        mockMvc.perform(get("/admin/vk").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(Matchers.containsString("корректный VK ID")))
    }

    @Test
    fun `перекрытие env - токен в БД при пустом env → канал идёт в реальную VK-отправку`() {
        settingsService.saveVk(VkSettingsForm(token = SECRET_TOKEN, apiVersion = "5.199"), actorEmail = "admin@test.local")
        assertThat(settingsService.vk().token).isEqualTo(SECRET_TOKEN)

        // env-токен пуст (бин-заглушка StubVkApi активен), но БД-настройка переопределяет:
        // канал выполняет реальную отправку через VK API. Базовый URL переопределён
        // (vk.api-url=http://127.0.0.1:1 — закрытый порт) → мгновенный connection refused →
        // SendResult.Error детерминированно (не заглушечный Success("stub")).
        val result = vkNotificationChannel.send(
            NotificationRecipient(email = null, vkUserId = 123456L, displayName = "Тест"),
            NotificationContent(subject = null, text = "test"),
        )
        assertThat(result).isInstanceOf(SendResult.Error::class.java)
    }

    @Test
    fun `перекрытие env - пустая БД и пустой env → канал делегирует заглушке (Success)`() {
        val result = vkNotificationChannel.send(
            NotificationRecipient(email = null, vkUserId = 123456L, displayName = "Тест"),
            NotificationContent(subject = null, text = "test"),
        )
        assertThat(result).isInstanceOf(SendResult.Success::class.java)
        assertThat((result as SendResult.Success).detail).isEqualTo("stub")
    }

    // ------------------------------------------------------------------
    // Права
    // ------------------------------------------------------------------

    @Test
    fun `не-супер-админ получает 403 на GET и POST настроек VK`() {
        val ordinary = createUser()
        val session = login(ordinary.email)

        mockMvc.perform(get("/admin/vk").session(session))
            .andExpect(status().isForbidden())
        mockMvc.perform(
            post("/admin/vk").with(csrf()).session(session)
                .param("apiVersion", "5.199"),
        ).andExpect(status().isForbidden())
        mockMvc.perform(
            post("/admin/vk/test").with(csrf()).session(session)
                .param("vkUserId", "123456"),
        ).andExpect(status().isForbidden())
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
        private const val SECRET_TOKEN = "vk-secret-token-abcdefghijklmnopqrstuvwxyz0123456789"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
