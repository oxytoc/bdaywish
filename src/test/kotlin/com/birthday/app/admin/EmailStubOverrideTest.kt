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
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.util.UUID

/**
 * Направление перекрытия env БД-настройками «env=smtp → БД=stub» (симметрично покрытию
 * «env=stub → БД=smtp» в [EmailSettingsTest]): супер-админ переключает провайдер в UI на
 * `stub`, хотя env-свойство `app.email.provider=smtp` (prod-дефолт, активен бин
 * [com.birthday.app.notification.delivery.SmtpNotificationDelivery]) — реальная отправка
 * ДОЛЖНА быть выключена:
 * - (а) доставка уведомлений ([NotificationDelivery]) не обращается к SMTP: возвращает
 *   Success(`stub`) — та же семантика, что у заглушки (outbox помечает SENT); при регрессии
 *   (гейт провайдера отсутствует) попытка реальной отправки на закрытый порт 127.0.0.1:1
 *   дала бы Error;
 * - (б) «тестовое письмо» из админ-панели даёт flash «реальная отправка выключена»
 *   (а не «отправлено» вопреки показанному provider=stub).
 *
 * Отдельный контекст: `app.email.provider=smtp` (TestPropertySource) — бин-топология
 * env=smtp (SmtpNotificationDelivery/SmtpEmailSender активны).
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = ["app.email.provider=smtp"])
@Testcontainers
class EmailStubOverrideTest {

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

    @BeforeEach
    fun cleanDb() {
        appSettingRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    @AfterEach
    fun cleanSettings() {
        appSettingRepository.deleteAll()
    }

    @Test
    fun `env=smtp + БД provider=stub — доставка уведомлений НЕ обращается к SMTP (Success stub)`() {
        settingsService.saveEmail(
            EmailSettingsForm(provider = "stub", host = "127.0.0.1", port = 1, username = "u", password = "p"),
            actorEmail = "admin@test.local",
        )
        assertThat(settingsService.email().provider).isEqualTo("stub")

        // Бин-доставка при env=smtp — SmtpNotificationDelivery; гейт провайдера (БД=stub)
        // подавляет реальную отправку. При регрессии (отправка без проверки провайдера)
        // попытка соединения с 127.0.0.1:1 (connection refused) дала бы SendResult.Error.
        val result = delivery.send("test@example.com", NotificationContent(subject = null, text = "test"))

        assertThat(result).isInstanceOf(SendResult.Success::class.java)
        assertThat((result as SendResult.Success).detail).isEqualTo("stub")
    }

    @Test
    fun `env=smtp + БД provider=stub — тестовое письмо из админки, flash «выключена» а не «отправлено»`() {
        val superadmin = createSuperadmin()
        val session = login(superadmin.email)
        settingsService.saveEmail(
            EmailSettingsForm(provider = "stub", host = "127.0.0.1", port = 1, username = "u", password = "p"),
            actorEmail = superadmin.email,
        )

        mockMvc.perform(post("/admin/email/test").with(csrf()).session(session))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/admin/email"))

        // Flash на целевой странице: «обработано заглушкой — реальная отправка выключена»,
        // НЕ «отправлено» (хотя env-провайдер — smtp, в UI показан provider=stub).
        mockMvc.perform(get("/admin/email").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(Matchers.containsString("заглушкой")))
            .andExpect(content().string(Matchers.containsString("выключена")))
            .andExpect(content().string(Matchers.not(Matchers.containsString("отправлено"))))
    }

    // ------------------------------------------------------------------
    // Хелперы
    // ------------------------------------------------------------------

    private fun createSuperadmin(): User {
        val email = "user-${UUID.randomUUID().toString().take(8)}@example.com"
        return userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = true
                consentGivenAt = Instant.now()
                isSuperadmin = true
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

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
