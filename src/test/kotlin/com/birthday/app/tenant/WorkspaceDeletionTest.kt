package com.birthday.app.tenant

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventService
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.model.NotificationLog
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
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.UUID

/**
 * Интеграционные тесты удаления команды (PLAN.md §5 M6, §13.12, §4.7 каскады):
 * - ADMIN удаляет workspace → каскад всей цепочки команды (members → events →
 *   contributions/notification_logs) на уровне БД (страж существующих каскадов V2–V7);
 * - `users` НЕ удаляются (решение §13.12 — мультикомандность); `last_active_workspace_id`,
 *   указывающий на удалённый workspace, чистится;
 * - MEMBER и не-member → [AccessDeniedException] → 403 (изоляция, правило 1 AGENTS.md);
 * - UI: POST `/workspaces/{id}/delete` (ADMIN → 302 /dashboard; MEMBER → 403),
 *   дашборд после удаления — fallback (следующая команда или CTA создания).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class WorkspaceDeletionTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var workspaceService: WorkspaceService
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var contributionRepository: ContributionRepository
    @Autowired private lateinit var notificationLogRepository: NotificationLogRepository
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var eventService: EventService
    @Autowired private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        // Порядок из-за FK: вложенные → внешние (каскады БД не срабатывают на deleteAll в порядке)
        notificationLogRepository.deleteAll()
        contributionRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Сервисный уровень: каскад + изоляция + судьба users
    // ------------------------------------------------------------------

    @Test
    fun `ADMIN удаляет workspace — каскад всей цепочки данных команды, users остаются`() {
        val admin = createUser("admin-${UUID.randomUUID().toString().take(8)}@example.com")
        val ws = createWorkspaceRaw()
        val adminMember = createMemberRaw(ws.id!!, admin.id, WorkspaceMemberRole.ADMIN)
        val colleague = createMemberRaw(ws.id!!, null, WorkspaceMemberRole.MEMBER)
        val event = createEvent(ws.id!!, colleague.id!!)
        // Взнос + уведомление — deepest-уровень цепочки (contributions/notification_logs)
        val contribution = contributionRepository.saveAndFlush(
            Contribution().apply {
                eventId = event.id
                payerMemberId = adminMember.id
                amount = 500
                paymentToken = newToken()
                status = PaymentStatus.PENDING
            }
        )
        val notification = notificationLogRepository.saveAndFlush(
            NotificationLog().apply {
                eventId = event.id
                memberId = colleague.id
                type = NotificationType.PAYMENT_REMINDER
                channel = com.birthday.app.notification.model.NotificationChannelType.EMAIL
            }
        )
        // admin ссылается на workspace как активный (чистка last_active_workspace_id)
        val adminEntity = userRepository.findById(admin.id!!).orElseThrow()
        adminEntity.lastActiveWorkspaceId = ws.id
        userRepository.saveAndFlush(adminEntity)

        workspaceService.deleteWorkspace(ws.id!!, admin.id!!)

        // Цепочка снесена каскадом (ВЛАДЕНИЕ: workspace → members → events → contributions/logs)
        assertThat(workspaceRepository.findById(ws.id!!)).isEmpty
        assertThat(workspaceMemberRepository.findByWorkspaceId(ws.id!!)).isEmpty()
        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).isEmpty()
        assertThat(contributionRepository.findById(contribution.id!!)).isEmpty()
        assertThat(notificationLogRepository.findById(notification.id!!)).isEmpty()

        // users НЕ удалены (решение §13.12 — мультикомандность)
        assertThat(userRepository.findById(admin.id!!)).isPresent
        // last_active_workspace_id на удалённый workspace очищен (гигиена; dangling и так
        // подменяется fallback'ом getActiveWorkspace, но накопления мусора не должно быть)
        assertThat(userRepository.findById(admin.id!!).orElseThrow().lastActiveWorkspaceId).isNull()
    }

    @Test
    fun `MEMBER не может удалить workspace — AccessDenied (изоляция)`() {
        val admin = createUser("admin2-${UUID.randomUUID().toString().take(8)}@example.com")
        val member = createUser("member2-${UUID.randomUUID().toString().take(8)}@example.com")
        val ws = createWorkspaceRaw()
        createMemberRaw(ws.id!!, admin.id, WorkspaceMemberRole.ADMIN)
        createMemberRaw(ws.id!!, member.id, WorkspaceMemberRole.MEMBER)

        assertThatThrownBy { workspaceService.deleteWorkspace(ws.id!!, member.id!!) }
            .isInstanceOf(AccessDeniedException::class.java)
        assertThat(workspaceRepository.findById(ws.id!!)).isPresent
    }

    @Test
    fun `не-member не может удалить чужой workspace — AccessDenied`() {
        val outsider = createUser("outsider-${UUID.randomUUID().toString().take(8)}@example.com")
        val admin = createUser("admin3-${UUID.randomUUID().toString().take(8)}@example.com")
        val ws = createWorkspaceRaw()
        createMemberRaw(ws.id!!, admin.id, WorkspaceMemberRole.ADMIN)

        assertThatThrownBy { workspaceService.deleteWorkspace(ws.id!!, outsider.id!!) }
            .isInstanceOf(AccessDeniedException::class.java)
        assertThat(workspaceRepository.findById(ws.id!!)).isPresent
    }

    @Test
    fun `после удаления дашборд — fallback на следующую команду или CTA создания`() {
        val user = createUser("fallback-${UUID.randomUUID().toString().take(8)}@example.com")
        val ws1 = createWorkspaceRaw()
        createMemberRaw(ws1.id!!, user.id, WorkspaceMemberRole.ADMIN)
        val ws2 = createWorkspaceRaw()
        createMemberRaw(ws2.id!!, user.id, WorkspaceMemberRole.MEMBER)
        // Активный — ws1 (порядок listWorkspacesForUser: по id, ws1 раньше)
        val session = login(user.email, PASSWORD)
        workspaceService.activateWorkspace(ws1.id!!, user.id!!, session)

        workspaceService.deleteWorkspace(ws1.id!!, user.id!!)

        // GET /dashboard — dangling-ключ ws1 подменяется fallback'ом на ws2 (MINOR-1: GET без записи)
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect { result ->
                val html = result.response.contentAsString
                assertThat(html).contains(ws2.name)
                assertThat(html).doesNotContain(ws1.name)
            }
    }

    // ------------------------------------------------------------------
    // Контроллер: POST /workspaces/{id}/delete
    // ------------------------------------------------------------------

    @Test
    fun `POST delete — ADMIN удаляет (302 на dashboard), workspace исчез`() {
        val admin = createUser("admin-ui-${UUID.randomUUID().toString().take(8)}@example.com")
        val ws = createWorkspaceRaw()
        createMemberRaw(ws.id!!, admin.id, WorkspaceMemberRole.ADMIN)
        val session = login(admin.email, PASSWORD)

        mockMvc.perform(post("/workspaces/${ws.id}/delete").session(session).with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))

        assertThat(workspaceRepository.findById(ws.id!!)).isEmpty
    }

    @Test
    fun `POST delete — MEMBER получает 403, workspace жив`() {
        val admin = createUser("admin-ui2-${UUID.randomUUID().toString().take(8)}@example.com")
        val member = createUser("member-ui-${UUID.randomUUID().toString().take(8)}@example.com")
        val ws = createWorkspaceRaw()
        createMemberRaw(ws.id!!, admin.id, WorkspaceMemberRole.ADMIN)
        createMemberRaw(ws.id!!, member.id, WorkspaceMemberRole.MEMBER)
        val session = login(member.email, PASSWORD)

        mockMvc.perform(post("/workspaces/${ws.id}/delete").session(session).with(csrf()))
            .andExpect(status().isForbidden())

        assertThat(workspaceRepository.findById(ws.id!!)).isPresent
    }

    // ------------------------------------------------------------------
    // Helpers (паттерны WorkspaceFlowTest / BirthdayCronTest)
    // ------------------------------------------------------------------

    private fun createUser(email: String): User =
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = true
                consentGivenAt = Instant.now()
            }
        )

    private fun createWorkspaceRaw(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда ${UUID.randomUUID().toString().take(8)}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    private fun createMemberRaw(workspaceId: Long, userId: Long?, role: WorkspaceMemberRole): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.userId = userId
                displayName = "Member ${UUID.randomUUID().toString().take(6)}"
                this.role = role
                birthDate = LocalDate.of(1990, 5, 15)
                email = "member-${UUID.randomUUID().toString().take(6)}@example.com"
            }
        )

    private fun createEvent(workspaceId: Long, memberId: Long): BirthdayEvent =
        eventService.createEventInternal(workspaceId, memberId, 2027)

    private fun login(email: String, password: String): MockHttpSession {
        val result = mockMvc.perform(
            post("/login").with(csrf())
                .param("username", email)
                .param("password", password),
        )
            .andExpect(status().is3xxRedirection())
            .andReturn()
        return result.request.getSession(false) as MockHttpSession
    }

    private fun newToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        const val PASSWORD = "password123"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}