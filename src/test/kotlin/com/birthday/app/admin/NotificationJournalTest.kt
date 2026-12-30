package com.birthday.app.admin

import com.birthday.app.admin.dto.NotificationJournalRow
import com.birthday.app.admin.repository.AppSettingRepository
import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.model.NotificationLog
import com.birthday.app.notification.model.NotificationStatus
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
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
import org.springframework.test.web.servlet.ResultMatcher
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
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Интеграционные тесты журнала уведомлений (`/admin/notifications`, только супер-админ):
 * - рендер: команда/событие/получатель, email получателя МАСКИРОВАН (конвенция ПДн в журналах —
 * полный email в HTML отсутствует); VK-получатель — «VK id N»;
 * - пустой журнал рендерится;
 * - фильтры (статус/канал/тип) сужают выборку; невалидное значение фильтра игнорируется;
 * - «Повторить» для ERROR: меняются ТОЛЬКО status→PENDING и next_retry_at→now
 * (attempts/error_message/sent_at — история доставки, не трогаются);
 * - retry к SENT-записи не применяется (flash-ошибка, запись не тронута);
 * - права: не-супер-админ → 403 на журнал и retry.
 *
 * Паттерн — как EmailSettingsTest: реальный PostgreSQL (Testcontainers), MockMvc,
 * логин через POST /login → серверная сессия.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class NotificationJournalTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var notificationLogRepository: NotificationLogRepository
    @Autowired private lateinit var appSettingRepository: AppSettingRepository
    @Autowired private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        notificationLogRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        appSettingRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Рендер журнала
    // ------------------------------------------------------------------

    @Test
    fun `GET - журнал рендерит строки — команда, событие, получатель маскирован`() {
        val session = login(createSuperadmin().email)
        val ws = createWorkspace("Команда Рождественских Дедов")
        val member = createMember(ws.id!!, email = "ivan.petrov@example.com")
        val event = createEvent(ws.id!!, member.id!!)
        createLog(event.id!!, member.id!!, channel = NotificationChannelType.EMAIL, status = NotificationStatus.ERROR)

        mockMvc.perform(get("/admin/notifications").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/notifications"))
            .andExpect(rowsSize(1))
            .andExpect(content().string(Matchers.containsString("Команда Рождественских Дедов")))
            .andExpect(content().string(Matchers.containsString("Иван Петров")))
            // Email получателя — маскированный (ПДн-конвенция журналов); полный адрес отсутствует
            .andExpect(content().string(Matchers.containsString("i***@example.com")))
            .andExpect(content().string(Matchers.not(Matchers.containsString("ivan.petrov@example.com"))))
            .andExpect(content().string(Matchers.containsString(event.eventDate.toString())))
    }

    @Test
    fun `GET - VK-получатель показан как VK id`() {
        val session = login(createSuperadmin().email)
        val ws = createWorkspace()
        val member = createMember(ws.id!!, email = "anna@example.com", vkUserId = 42)
        val event = createEvent(ws.id!!, member.id!!)
        createLog(event.id!!, member.id!!, channel = NotificationChannelType.VK, status = NotificationStatus.SENT)

        mockMvc.perform(get("/admin/notifications").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(Matchers.containsString("VK id 42")))
    }

    @Test
    fun `GET - пустой журнал рендерится`() {
        val session = login(createSuperadmin().email)

        mockMvc.perform(get("/admin/notifications").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/notifications"))
            .andExpect(rowsSize(0))
            .andExpect(content().string(Matchers.containsString("Журнал пуст")))
    }

    // ------------------------------------------------------------------
    // Фильтры
    // ------------------------------------------------------------------

    @Test
    fun `фильтры - статус, канал и тип сужают выборку — невалидное значение игнорируется`() {
        val session = login(createSuperadmin().email)
        val ws = createWorkspace()
        val memberEmail = createMember(ws.id!!, email = "email-user@example.com", displayName = "Пользователь Email")
        val memberVk = createMember(ws.id!!, email = "vk-user@example.com", vkUserId = 7, displayName = "Пользователь VK")
        val event = createEvent(ws.id!!, memberEmail.id!!)

        createLog(event.id!!, memberEmail.id!!, channel = NotificationChannelType.EMAIL, status = NotificationStatus.ERROR, type = NotificationType.WISH_REQUEST)
        createLog(event.id!!, memberVk.id!!, channel = NotificationChannelType.VK, status = NotificationStatus.SENT, type = NotificationType.FUNDRAISING_START)
        createLog(event.id!!, memberEmail.id!!, channel = NotificationChannelType.EMAIL, status = NotificationStatus.PENDING, type = NotificationType.PAYMENT_REMINDER, remindNo = 1)

        // Без фильтров — все три записи
        mockMvc.perform(get("/admin/notifications").session(session))
            .andExpect(rowsSize(3))

        // По статусу: только ERROR-запись (Email-канал), VK-запись отсеяна
        mockMvc.perform(get("/admin/notifications").param("status", "ERROR").session(session))
            .andExpect(rowsSize(1))
            .andExpect(content().string(Matchers.containsString("Пользователь Email")))
            .andExpect(content().string(Matchers.not(Matchers.containsString("Пользователь VK"))))

        // По каналу: только VK-запись
        mockMvc.perform(get("/admin/notifications").param("channel", "VK").session(session))
            .andExpect(rowsSize(1))
            .andExpect(content().string(Matchers.containsString("Пользователь VK")))
            .andExpect(content().string(Matchers.not(Matchers.containsString("Пользователь Email"))))

        // По типу: только FUNDRAISING_START
        mockMvc.perform(get("/admin/notifications").param("type", "FUNDRAISING_START").session(session))
            .andExpect(rowsSize(1))

        // Комбинация: канал + статус
        mockMvc.perform(get("/admin/notifications").param("channel", "EMAIL").param("status", "PENDING").session(session))
            .andExpect(rowsSize(1))

        // Невалидное значение фильтра → без фильтра (все записи), страница не падает
        mockMvc.perform(get("/admin/notifications").param("status", "BOGUS").session(session))
            .andExpect(rowsSize(3))
    }

    // ------------------------------------------------------------------
    // Ручная переотправка (retry)
    // ------------------------------------------------------------------

    @Test
    fun `retry для ERROR - меняет только status и next_retry_at, история доставки сохраняется`() {
        val session = login(createSuperadmin().email)
        val ws = createWorkspace()
        val member = createMember(ws.id!!)
        val event = createEvent(ws.id!!, member.id!!)
        val log = createLog(
            event.id!!, member.id!!,
            channel = NotificationChannelType.EMAIL,
            status = NotificationStatus.ERROR,
            attempts = 3,
            errorMessage = "SMTP-отправка не удалась: connection refused",
        )
        assertThat(log.nextRetryAt).isNull() // терминальный ERROR — не перечитывается sender'ом

        mockMvc.perform(post("/admin/notifications/${log.id}/retry").with(csrf()).session(session))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/admin/notifications"))

        val updated = notificationLogRepository.findById(log.id!!).orElseThrow()
        val now = Instant.now()
        // Меняются ТОЛЬКО status и next_retry_at
        assertThat(updated.status).isEqualTo(NotificationStatus.PENDING)
        assertThat(updated.nextRetryAt).isNotNull()
        assertThat(updated.nextRetryAt!!).isBetween(now.minus(1, ChronoUnit.MINUTES), now.plus(1, ChronoUnit.MINUTES))
        // История доставки не тронута
        assertThat(updated.attempts).isEqualTo(3)
        assertThat(updated.errorMessage).isEqualTo("SMTP-отправка не удалась: connection refused")
        assertThat(updated.sentAt).isNull()

        // Flash успеха показывается на целевой странице
        mockMvc.perform(get("/admin/notifications").session(session))
            .andExpect(content().string(Matchers.containsString("повторной отправки")))
    }

    @Test
    fun `retry к SENT-записи не применяется - flash-ошибка, запись не тронута`() {
        val session = login(createSuperadmin().email)
        val ws = createWorkspace()
        val member = createMember(ws.id!!)
        val event = createEvent(ws.id!!, member.id!!)
        // Усечение до секунд: TIMESTAMPTZ хранит микросекунды, а на платформах с
        // наносекундной точностью часов (Linux CI) ns-составляющая Instant.now()
        // усечётся при записи — строгий isEqualTo упал бы (flaky). Конвенция
        // значений, уходящих в БД, как в TenantPersistenceTest/UserPersistenceTest.
        val sentAt = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS)
        val log = createLog(
            event.id!!, member.id!!,
            channel = NotificationChannelType.EMAIL,
            status = NotificationStatus.SENT,
            attempts = 1,
            sentAt = sentAt,
        )

        mockMvc.perform(post("/admin/notifications/${log.id}/retry").with(csrf()).session(session))
            .andExpect(status().is3xxRedirection())

        val updated = notificationLogRepository.findById(log.id!!).orElseThrow()
        assertThat(updated.status).isEqualTo(NotificationStatus.SENT)
        assertThat(updated.sentAt).isEqualTo(sentAt)
        assertThat(updated.nextRetryAt).isNull()

        mockMvc.perform(get("/admin/notifications").session(session))
            .andExpect(content().string(Matchers.containsString("не в статусе ERROR")))
    }

    @Test
    fun `error_message с полным email - маскируется в журнале (ПДн не утекают в обход колонки получателя)`() {
        val session = login(createSuperadmin().email)
        val ws = createWorkspace()
        val member = createMember(ws.id!!, email = "recipient@example.com")
        val event = createEvent(ws.id!!, member.id!!)
        // Сырое сообщение JavaMail содержит адрес получателя — типичный источник утечки ПДн
        createLog(
            event.id!!, member.id!!,
            channel = NotificationChannelType.EMAIL,
            status = NotificationStatus.ERROR,
            attempts = 5,
            errorMessage = "550 User unknown <death-of-inbox@example.com>",
        )
        // Не-ASCII local-part — маскируется наравне с ASCII (Unicode-классы в EMAIL_LIKE)
        createLog(
            event.id!!, member.id!!,
            channel = NotificationChannelType.EMAIL,
            status = NotificationStatus.ERROR,
            remindNo = 1,
            attempts = 5,
            errorMessage = "550 User unknown <иван@example.com>",
        )

        mockMvc.perform(get("/admin/notifications").session(session))
            .andExpect(status().isOk())
            // Маскированные формы из error_message присутствуют…
            .andExpect(content().string(Matchers.containsString("d***@example.com")))
            .andExpect(content().string(Matchers.containsString("и***@example.com")))
            // …полные email'ы из error_message — ОТСУТСТВУЮТ (конвенция ПДн в журналах)
            .andExpect(content().string(Matchers.not(Matchers.containsString("death-of-inbox@example.com"))))
            .andExpect(content().string(Matchers.not(Matchers.containsString("иван@example.com"))))
            // Колонка получателя маскируется как прежде
            .andExpect(content().string(Matchers.containsString("r***@example.com")))
            .andExpect(content().string(Matchers.not(Matchers.containsString("recipient@example.com"))))
    }

    // ------------------------------------------------------------------
    // Права
    // ------------------------------------------------------------------

    @Test
    fun `не-супер-админ получает 403 на журнал и retry`() {
        val session = login(createUser().email)

        mockMvc.perform(get("/admin/notifications").session(session))
            .andExpect(status().isForbidden())
        mockMvc.perform(post("/admin/notifications/1/retry").with(csrf()).session(session))
            .andExpect(status().isForbidden())
    }

    // ------------------------------------------------------------------
    // Хелперы
    // ------------------------------------------------------------------

    /** Проверка размера коллекции строк журнала в модели (точный подсчёт — без матчеров). */
    private fun rowsSize(expected: Int): ResultMatcher = ResultMatcher { result ->
        @Suppress("UNCHECKED_CAST")
        val rows = result.getModelAndView()!!.model["rows"] as List<NotificationJournalRow>
        assertThat(rows).hasSize(expected)
    }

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

    private fun createWorkspace(name: String = "Команда-${UUID.randomUUID().toString().take(6)}"): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                this.name = name
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    private fun createMember(
        workspaceId: Long,
        email: String? = "member-${UUID.randomUUID().toString().take(6)}@example.com",
        vkUserId: Long? = null,
        displayName: String = "Иван Петров",
    ): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.displayName = displayName
                birthDate = LocalDate.of(1990, 5, 15)
                role = WorkspaceMemberRole.MEMBER
                this.email = email
                this.vkUserId = vkUserId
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

    private fun createLog(
        eventId: Long,
        memberId: Long,
        channel: NotificationChannelType,
        status: NotificationStatus,
        type: NotificationType = NotificationType.WISH_REQUEST,
        remindNo: Int = 0,
        attempts: Int = 0,
        errorMessage: String? = null,
        sentAt: Instant? = null,
    ): NotificationLog =
        notificationLogRepository.saveAndFlush(
            NotificationLog().apply {
                this.eventId = eventId
                this.memberId = memberId
                this.channel = channel
                this.type = type
                this.remindNo = remindNo
                this.status = status
                this.attempts = attempts
                this.errorMessage = errorMessage
                this.sentAt = sentAt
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
