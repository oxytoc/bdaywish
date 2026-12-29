package com.birthday.app.admin

import com.birthday.app.admin.dto.EmailSettingsForm
import com.birthday.app.admin.dto.VkSettingsForm
import com.birthday.app.admin.repository.AppSettingRepository
import com.birthday.app.admin.service.AdminOverviewService
import com.birthday.app.admin.service.IntegrationSettingsService
import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.model.NotificationLog
import com.birthday.app.notification.model.NotificationStatus
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.payment.model.Contribution
import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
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
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.view
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Интеграционные тесты обзора и аудита (`/admin`, только супер-админ):
 * - счётчики точны (созданы данные → числа на обзоре совпадают);
 * - статусы интеграций отражают ЭФФЕКТИВНЫЕ значения (БД перекрывает env: provider=smtp
 *   в БД → обзор показывает smtp; VK-токен задан → «токен задан»);
 * - последние ошибки доставки подтягиваются (топ-5 ERROR-записей outbox'а);
 * - аудит настроек показывает key/когда/кем БЕЗ значений (секрет в HTML отсутствует);
 * - права: не-супер-админ → 403.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AdminOverviewTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var contributionRepository: ContributionRepository
    @Autowired private lateinit var notificationLogRepository: NotificationLogRepository
    @Autowired private lateinit var appSettingRepository: AppSettingRepository
    @Autowired private lateinit var settingsService: IntegrationSettingsService
    @Autowired private lateinit var overviewService: AdminOverviewService
    @Autowired private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        notificationLogRepository.deleteAll()
        contributionRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        appSettingRepository.deleteAll()
        userRepository.deleteAll()
    }

    @AfterEach
    fun cleanSettings() {
        // Настройки не должны протекать между тестами класса (общая БД контекста)
        appSettingRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Счётчики
    // ------------------------------------------------------------------

    @Test
    fun `счётчики точны - созданные данные дают точные числа на обзоре`() {
        val superadmin = createUser(superadmin = true)
        createUser()
        val ws1 = createWorkspace()
        val ws2 = createWorkspace()
        val member = createMember(ws1.id!!)
        val event1 = createEvent(ws1.id!!, member.id!!)
        val event2 = createEvent(ws2.id!!, createMember(ws2.id!!).id!!)
        createContribution(event1.id!!, member.id!!)

        val overview = overviewService.overview()
        assertThat(overview.userCount).isEqualTo(2)
        assertThat(overview.workspaceCount).isEqualTo(2)
        assertThat(overview.eventCount).isEqualTo(2)
        assertThat(overview.contributionCount).isEqualTo(1)

        // Страница рендерится: блок статистики и ссылки на разделы на месте
        val session = login(superadmin.email)
        mockMvc.perform(get("/admin").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/index"))
            .andExpect(model().attributeExists("overview"))
            .andExpect(content().string(Matchers.containsString("Статистика")))
            .andExpect(content().string(Matchers.containsString("/admin/scheduler")))
            .andExpect(content().string(Matchers.containsString("/admin/notifications")))
    }

    // ------------------------------------------------------------------
    // Статусы интеграций (эффективные: БД перекрывает env)
    // ------------------------------------------------------------------

    @Test
    fun `статусы интеграций - дефолт env — email stub, VK-токен не задан`() {
        val overview = overviewService.overview()
        assertThat(overview.emailProvider).isEqualTo("stub")
        assertThat(overview.vkConfigured).isFalse()
        assertThat(overview.vkApiVersion).isNotBlank()
    }

    @Test
    fun `статусы интеграций - БД-перекрытие отражается на обзоре`() {
        settingsService.saveEmail(
            EmailSettingsForm(
                provider = "smtp",
                host = "smtp.test.local",
                port = 587,
                username = "mailer",
                password = "pw",
                from = "noreply@test.local",
            ),
            actorEmail = "admin@test.local",
        )
        settingsService.saveVk(VkSettingsForm(token = "vk-token-123", apiVersion = "5.199"), actorEmail = "admin@test.local")

        val overview = overviewService.overview()
        assertThat(overview.emailProvider).isEqualTo("smtp")
        assertThat(overview.emailFrom).isEqualTo("noreply@test.local")
        assertThat(overview.vkConfigured).isTrue()

        // Страница рендерится с эффективными статусами
        val session = login(createSuperadmin().email)
        mockMvc.perform(get("/admin").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(Matchers.containsString("smtp — реальная отправка")))
            .andExpect(content().string(Matchers.containsString("токен задан — реальная отправка")))
    }

    // ------------------------------------------------------------------
    // Последние ошибки доставки
    // ------------------------------------------------------------------

    @Test
    fun `последние ошибки - топ-5 ERROR-записей outbox'а подтягиваются на обзор`() {
        val ws = createWorkspace()
        val event = createEvent(ws.id!!, createMember(ws.id!!).id!!)
        // 6 ERROR-записей (разные получатели — unique (event, member, type, remind_no));
        // на обзор должен попасть топ-5 (самые свежие), самая старая — отсеивается
        val members = (1..6).map { createMember(ws.id!!, displayName = "Получатель ошибок $it") }
        members.forEach { member ->
            notificationLogRepository.saveAndFlush(
                NotificationLog().apply {
                    eventId = event.id
                    memberId = member.id
                    channel = NotificationChannelType.EMAIL
                    type = NotificationType.WISH_REQUEST
                    status = NotificationStatus.ERROR
                    attempts = 5
                    errorMessage = "Ошибка доставки $member.id"
                }
            )
        }

        val overview = overviewService.overview()
        assertThat(overview.recentErrors).hasSize(5)
        assertThat(overview.recentErrors).allMatch { it.status == NotificationStatus.ERROR }

        val session = login(createSuperadmin().email)
        mockMvc.perform(get("/admin").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(Matchers.containsString("Получатель ошибок 6"))) // самая свежая — в топ-5
            .andExpect(content().string(Matchers.not(Matchers.containsString("Получатель ошибок 1")))) // самая старая — вне топ-5
            .andExpect(content().string(Matchers.containsString("/admin/notifications?status=ERROR")))
    }

    // ------------------------------------------------------------------
    // Аудит изменений настроек (без значений)
    // ------------------------------------------------------------------

    @Test
    fun `аудит показывает key и когда и кем - без значений, секрет в HTML отсутствует`() {
        val superadmin = createSuperadmin()
        val secret = "secret-smtp-pw-0123456789"
        settingsService.saveEmail(
            EmailSettingsForm(
                provider = "smtp",
                host = "smtp.test.local",
                port = 587,
                username = "mailer",
                password = secret,
                from = "noreply@test.local",
            ),
            actorEmail = superadmin.email,
        )
        settingsService.saveVk(VkSettingsForm(token = "vk-secret-token", apiVersion = "5.199"), actorEmail = superadmin.email)

        val overview = overviewService.overview()
        // Аудит содержит ключи (включая секретные) и автора — БЕЗ значений
        val keys = overview.settingsAudit.map { it.key }
        assertThat(keys).contains("email.provider", "email.password", "vk.token")
        assertThat(overview.settingsAudit).allMatch { it.updatedBy == superadmin.email }
        assertThat(overview.settingsAudit).allMatch { it.updatedAt.isBefore(Instant.now().plus(1, ChronoUnit.MINUTES)) }

        val session = login(superadmin.email)
        mockMvc.perform(get("/admin").session(session))
            .andExpect(status().isOk())
            // Ключи и автор видны…
            .andExpect(content().string(Matchers.containsString("email.password")))
            .andExpect(content().string(Matchers.containsString(superadmin.email)))
            // …значения — НИГДЕ: ни plaintext секрета, ни его шифртекста, ни VK-токена
            .andExpect(content().string(Matchers.not(Matchers.containsString(secret))))
            .andExpect(content().string(Matchers.not(Matchers.containsString("vk-secret-token"))))
            .andExpect(content().string(Matchers.not(Matchers.containsString("ENC:v1:"))))
    }

    @Test
    fun `блок последних ошибок - email из error_message маскируется на обзоре`() {
        val ws = createWorkspace()
        val member = createMember(ws.id!!, email = "overview-recipient@example.com")
        val event = createEvent(ws.id!!, member.id!!)
        notificationLogRepository.saveAndFlush(
            NotificationLog().apply {
                eventId = event.id
                memberId = member.id
                channel = NotificationChannelType.EMAIL
                type = NotificationType.WISH_REQUEST
                status = NotificationStatus.ERROR
                attempts = 5
                errorMessage = "550 User unknown <leaked-addr@example.com>"
            }
        )

        val session = login(createSuperadmin().email)
        mockMvc.perform(get("/admin").session(session))
            .andExpect(status().isOk())
            // Маскированная форма из error_message присутствует…
            .andExpect(content().string(Matchers.containsString("l***@example.com")))
            // …полный email из error_message — ОТСУТСТВУЕТ (блок ошибок на обзоре рендерит
            // error_message наряду с журналом — маскирование обязательно в обоих местах)
            .andExpect(content().string(Matchers.not(Matchers.containsString("leaked-addr@example.com"))))
            .andExpect(content().string(Matchers.not(Matchers.containsString("overview-recipient@example.com"))))
    }

    // ------------------------------------------------------------------
    // Права
    // ------------------------------------------------------------------

    @Test
    fun `не-супер-админ получает 403 на обзор`() {
        val session = login(createUser().email)

        mockMvc.perform(get("/admin").session(session))
            .andExpect(status().isForbidden())
    }

    // ------------------------------------------------------------------
    // Хелперы
    // ------------------------------------------------------------------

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
            .andReturn()
        return result.request.getSession(false) as MockHttpSession
    }

    private fun createWorkspace(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID().toString().take(6)}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    private fun createMember(
        workspaceId: Long,
        displayName: String = "Иван Петров",
        email: String? = "member-${UUID.randomUUID().toString().take(6)}@example.com",
    ): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.displayName = displayName
                birthDate = LocalDate.of(1990, 5, 15)
                role = WorkspaceMemberRole.MEMBER
                this.email = email
            }
        )

    private fun createEvent(workspaceId: Long, birthdayMemberId: Long): BirthdayEvent =
        birthdayEventRepository.saveAndFlush(
            BirthdayEvent().apply {
                this.workspaceId = workspaceId
                this.birthdayMemberId = birthdayMemberId
                eventDate = LocalDate.of(2026, 12, 20)
                status = BirthdayEventStatus.UPCOMING
                magicToken = "token-${UUID.randomUUID()}"
                magicTokenExpiresAt = Instant.now().plus(7, ChronoUnit.DAYS)
            }
        )

    private fun createContribution(eventId: Long, payerMemberId: Long): Contribution =
        contributionRepository.saveAndFlush(
            Contribution().apply {
                this.eventId = eventId
                this.payerMemberId = payerMemberId
                amount = 500
                paymentToken = "pay-${UUID.randomUUID()}"
                status = PaymentStatus.PENDING
            }
        )

    companion object {
        private const val PASSWORD = "password123"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
