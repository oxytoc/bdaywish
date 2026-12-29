package com.birthday.app.tenant

import com.birthday.app.colleague.dto.MemberRow
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Интеграционные тесты передачи прав администратора команды
 * `POST /workspaces/{id}/transfer-admin`: передача прав (цель → ADMIN, actor остаётся
 * ADMIN), передача с понижением себя (actor → MEMBER, цель → ADMIN, команда не остаётся
 * без ADMIN), цели-уже-ADMIN (no-op повышения + понижение actor'а), изоляция
 * (MEMBER / чужой workspace / коллега другой команды → 403), отказ незаявленной цели
 * (user_id null), отказ себе (гард «последний ADMIN»: понижение себя без повышения цели
 * невозможно), обязательность выбора цели и рендер формы передачи на странице настроек
 * (кандидаты — claimed-коллеги без роли ADMIN, кроме себя).
 *
 * Паттерн — как WorkspaceSettingsTest: реальный PostgreSQL (Testcontainers), MockMvc,
 * логин через POST /login → серверная сессия; бизнес-ошибки — flash на странице настроек.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class WorkspaceAdminTransferTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Успешная передача
    // ------------------------------------------------------------------

    @Test
    fun `transfer — цель становится ADMIN, actor остаётся ADMIN (без понижения)`() {
        val s = setup()
        val target = newMember(s.ws.id!!, "Будущий админ", LocalDate.of(1987, 7, 7), userId = createUser().id)

        mockMvc.perform(
            post(transferPath(s)).session(s.adminSession).with(csrf())
                .param("targetMemberId", target.id.toString()),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(settingsPath(s)))

        assertThat(roleOf(target.id!!)).isEqualTo(WorkspaceMemberRole.ADMIN)
        assertThat(roleOf(s.adminMember.id!!)).isEqualTo(WorkspaceMemberRole.ADMIN)
        assertThat(settingsHtml(s)).contains("Права администратора переданы")
        // Мульти-ADMIN допустим: в команде два ADMIN'а.
        assertThat(adminCount(s.ws.id!!)).isEqualTo(2)
    }

    @Test
    fun `transfer + понижение себя — actor становится MEMBER, цель ADMIN, команда не остаётся без ADMIN`() {
        val s = setup()
        val target = newMember(s.ws.id!!, "Новый админ", LocalDate.of(1987, 7, 7), userId = createUser().id)

        mockMvc.perform(
            post(transferPath(s)).session(s.adminSession).with(csrf())
                .param("targetMemberId", target.id.toString())
                .param("demoteSelf", "on"),
        )
            .andExpect(status().is3xxRedirection())
            // После понижения actor уже не ADMIN — настройки недоступны, редирект на дашборд.
            .andExpect(redirectedUrl("/dashboard"))

        assertThat(roleOf(target.id!!)).isEqualTo(WorkspaceMemberRole.ADMIN)
        assertThat(roleOf(s.adminMember.id!!)).isEqualTo(WorkspaceMemberRole.MEMBER)
        assertThat(adminCount(s.ws.id!!)).isEqualTo(1) // админ остался — цель
        assertThat(dashboardHtml(s)).contains("Права переданы — вы стали участником команды")
    }

    @Test
    fun `transfer — цель уже ADMIN — повышение no-op, понижение себя проходит (гард сохранён)`() {
        val s = setup()
        val secondAdminUser = createUser()
        val secondAdmin = newMember(
            s.ws.id!!, "Второй админ", LocalDate.of(1985, 5, 5),
            userId = secondAdminUser.id, role = WorkspaceMemberRole.ADMIN,
        )

        mockMvc.perform(
            post(transferPath(s)).session(s.adminSession).with(csrf())
                .param("targetMemberId", secondAdmin.id.toString())
                .param("demoteSelf", "on"),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))

        assertThat(roleOf(secondAdmin.id!!)).isEqualTo(WorkspaceMemberRole.ADMIN) // no-op повышения
        assertThat(roleOf(s.adminMember.id!!)).isEqualTo(WorkspaceMemberRole.MEMBER)
        assertThat(adminCount(s.ws.id!!)).isEqualTo(1) // второй админ — единственный ADMIN команды
        assertThat(dashboardHtml(s)).contains("Права переданы — вы стали участником команды")
    }

    // ------------------------------------------------------------------
    // Ошибки цели
    // ------------------------------------------------------------------

    @Test
    fun `transfer — незаявленному коллеге (user_id null) — flash-ошибка, роли не изменены`() {
        val s = setup()
        val unclaimed = newMember(s.ws.id!!, "Незаявленный", LocalDate.of(1991, 11, 11)) // userId = null

        mockMvc.perform(
            post(transferPath(s)).session(s.adminSession).with(csrf())
                .param("targetMemberId", unclaimed.id.toString()),
        )
            .andExpect(status().is3xxRedirection())

        val html = settingsHtml(s)
        assertThat(html).contains("только заявленному коллеге")
        assertThat(roleOf(unclaimed.id!!)).isEqualTo(WorkspaceMemberRole.MEMBER)
        assertThat(roleOf(s.adminMember.id!!)).isEqualTo(WorkspaceMemberRole.ADMIN)
    }

    @Test
    fun `transfer — коллеге ДРУГОЙ команды (изоляция) — 403, роли не изменены`() {
        val s = setup()
        val otherWs = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Чужая команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )
        val otherMember = newMember(otherWs.id!!, "Чужой коллега", LocalDate.of(1990, 9, 9), userId = createUser().id)

        mockMvc.perform(
            post(transferPath(s)).session(s.adminSession).with(csrf())
                .param("targetMemberId", otherMember.id.toString()),
        )
            .andExpect(status().isForbidden())

        assertThat(roleOf(otherMember.id!!)).isEqualTo(WorkspaceMemberRole.MEMBER)
        assertThat(roleOf(s.adminMember.id!!)).isEqualTo(WorkspaceMemberRole.ADMIN)
    }

    @Test
    fun `transfer — себе — flash-ошибка, actor остаётся ADMIN (гард последнего ADMIN)`() {
        val s = setup() // единственный ADMIN

        // Понижение себя без повышения цели невозможно: цель «сам себе» отклоняется,
        // роль actor'а не меняется — команда не остаётся без ADMIN'а.
        mockMvc.perform(
            post(transferPath(s)).session(s.adminSession).with(csrf())
                .param("targetMemberId", s.adminMember.id.toString())
                .param("demoteSelf", "on"),
        )
            .andExpect(status().is3xxRedirection())

        val html = settingsHtml(s)
        assertThat(html).contains("Нельзя передать права самому себе")
        assertThat(roleOf(s.adminMember.id!!)).isEqualTo(WorkspaceMemberRole.ADMIN)
        assertThat(adminCount(s.ws.id!!)).isEqualTo(1)
    }

    @Test
    fun `transfer — без выбора цели — flash-ошибка, роли не изменены`() {
        val s = setup()

        mockMvc.perform(
            post(transferPath(s)).session(s.adminSession).with(csrf()),
        )
            .andExpect(status().is3xxRedirection())

        assertThat(settingsHtml(s)).contains("Выберите коллегу")
        assertThat(roleOf(s.adminMember.id!!)).isEqualTo(WorkspaceMemberRole.ADMIN)
    }

    // ------------------------------------------------------------------
    // Изоляция: MEMBER и чужой workspace → 403
    // ------------------------------------------------------------------

    @Test
    fun `transfer — MEMBER получает 403, роли не изменены`() {
        val s = setup()
        val memberUser = createUser()
        val memberRow = newMember(s.ws.id!!, "Рядовой", LocalDate.of(1990, 5, 5), userId = memberUser.id)
        val target = newMember(s.ws.id!!, "Цель", LocalDate.of(1987, 7, 7), userId = createUser().id)

        mockMvc.perform(
            post(transferPath(s)).session(login(memberUser.email)).with(csrf())
                .param("targetMemberId", target.id.toString()),
        )
            .andExpect(status().isForbidden())

        assertThat(roleOf(target.id!!)).isEqualTo(WorkspaceMemberRole.MEMBER)
        assertThat(roleOf(memberRow.id!!)).isEqualTo(WorkspaceMemberRole.MEMBER)
        assertThat(roleOf(s.adminMember.id!!)).isEqualTo(WorkspaceMemberRole.ADMIN)
    }

    @Test
    fun `transfer — чужой workspace (не member) получает 403, роли не изменены`() {
        val s = setup()
        val outsider = createUser()
        val target = newMember(s.ws.id!!, "Цель", LocalDate.of(1987, 7, 7), userId = createUser().id)

        mockMvc.perform(
            post(transferPath(s)).session(login(outsider.email)).with(csrf())
                .param("targetMemberId", target.id.toString()),
        )
            .andExpect(status().isForbidden())

        assertThat(roleOf(target.id!!)).isEqualTo(WorkspaceMemberRole.MEMBER)
        assertThat(roleOf(s.adminMember.id!!)).isEqualTo(WorkspaceMemberRole.ADMIN)
    }

    // ------------------------------------------------------------------
    // UI: форма передачи на странице настроек
    // ------------------------------------------------------------------

    @Test
    fun `settings GET — форма передачи — кандидаты — claimed-коллеги без ADMIN, кроме себя`() {
        val s = setup()
        val candidate = newMember(s.ws.id!!, "Кандидат Петя", LocalDate.of(1987, 7, 7), userId = createUser().id)
        newMember(s.ws.id!!, "Незаявный Коля", LocalDate.of(1991, 11, 11)) // userId = null — не кандидат
        newMember(
            s.ws.id!!, "Второй админ", LocalDate.of(1985, 5, 5),
            userId = createUser().id, role = WorkspaceMemberRole.ADMIN,
        ) // уже ADMIN — не кандидат

        val expected = MemberRow(
            id = candidate.id!!,
            displayName = "Кандидат Петя",
            birthDate = LocalDate.of(1987, 7, 7),
            email = candidate.email,
            role = WorkspaceMemberRole.MEMBER,
            inviteSentAt = null,
            claimed = true,
            vkConnected = false,
        )

        mockMvc.perform(get(settingsPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Передача прав администратора")))
            .andExpect(content().string(containsString("Передать права и стать участником")))
            .andExpect(model().attributeExists("transferCandidates"))
            // Единственный кандидат — заявленный коллега без ADMIN'а (незаявленный,
            // второй админ и сам actor'а в списке нет).
            .andExpect(model().attribute("transferCandidates", listOf(expected)))
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн WorkspaceSettingsTest)
    // ------------------------------------------------------------------

    private class Setup(
        val ws: Workspace,
        val adminMember: WorkspaceMember,
        val adminSession: MockHttpSession,
    )

    private fun setup(): Setup {
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                timezone = "Europe/Moscow"
            }
        )
        val adminUser = createUser()
        val adminMember = newMember(
            ws.id!!, "Админ команды", LocalDate.of(1990, 1, 10),
            userId = adminUser.id, role = WorkspaceMemberRole.ADMIN,
        )
        return Setup(ws, adminMember, login(adminUser.email))
    }

    private fun settingsPath(s: Setup) = "/workspaces/${s.ws.id}/settings"

    private fun transferPath(s: Setup) = "/workspaces/${s.ws.id}/transfer-admin"

    /** HTML страницы настроек (потребляет flash предыдущего POST). */
    private fun settingsHtml(s: Setup): String =
        mockMvc.perform(get(settingsPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

    /** HTML дашборда (потребляет flash предыдущего POST — редирект после понижения себя). */
    private fun dashboardHtml(s: Setup): String =
        mockMvc.perform(get("/dashboard").session(s.adminSession))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

    private fun roleOf(memberId: Long): WorkspaceMemberRole =
        workspaceMemberRepository.findById(memberId).orElseThrow().role

    private fun adminCount(workspaceId: Long): Long =
        workspaceMemberRepository.countByWorkspaceIdAndRole(workspaceId, WorkspaceMemberRole.ADMIN)

    private fun createUser(email: String? = null): User =
        userRepository.saveAndFlush(
            User().apply {
                this.email = email ?: "user-${UUID.randomUUID().toString().take(8)}@example.com"
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = true
                consentGivenAt = Instant.now()
            }
        )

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

    private fun newMember(
        workspaceId: Long,
        displayName: String,
        birthDate: LocalDate,
        userId: Long? = null,
        role: WorkspaceMemberRole = WorkspaceMemberRole.MEMBER,
    ): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.userId = userId
                this.displayName = displayName
                this.birthDate = birthDate
                this.role = role
                email = "member-${UUID.randomUUID().toString().take(8)}@example.com"
            }
        )

    companion object {
        const val PASSWORD = "password123"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
