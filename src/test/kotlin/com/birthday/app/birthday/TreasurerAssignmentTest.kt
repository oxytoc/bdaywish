package com.birthday.app.birthday

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.BirthdayMemberTreasurerException
import com.birthday.app.birthday.service.EventService
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Интеграционные тесты M7.1 (PLAN.md §5, §13.14: **управление ≠ просмотр**) — разблокировка
 * назначения treasurer'а для ADMIN-именинника (дедлок §0.2 п.1):
 * - нейтральный POST `/{eid}/treasurer`: ADMIN-именинник назначает treasurer'а своего события,
 *   ответ НЕ содержит wish/статус/взносы (redirect на список + flash);
 * - MEMBER → 403; чужой workspace (не-member, ADMIN другой команды или кандидат из другой
 *   команды) → 403; именинник-кандидат → flash-ошибка, treasurer не сохранён;
 * - default-treasurer == именинник → событие создаётся с treasurer = null (латентный баг §0.2 п.2);
 * - регрессия anti-spoiler (b): просмотр детали своего активного события — по-прежнему 403;
 * - UI: нейтральный блок «Ваш день рождения» в списке событий и на дашборде (кандидаты без
 *   именинника, без статуса/вишлиста/сумм); MEMBER-имениннику блок НЕ рендерится.
 *
 * Паттерн — EventSettingsTest: реальный PostgreSQL (Testcontainers), MockMvc, логин через POST /login.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class TreasurerAssignmentTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var birthdayEventRepository: BirthdayEventRepository

    @Autowired
    private lateinit var eventService: EventService

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Нейтральное назначение treasurer'а (POST /{eid}/treasurer)
    // ------------------------------------------------------------------

    @Test
    fun `ADMIN-именинник назначает treasurer своего события — redirect на список, treasurer сохранён, ответ без спойлеров`() {
        val s = setupAdminBirthday()
        val candidate = newMember(s.ws.id!!, "Кандидат в treasurerы", LocalDate.of(1990, 7, 7))
        // Спойлерные данные события — в ответ НЕ должны попасть (wish/статус/взносы)
        val managed = reload(s.event.id!!)
        managed.wishType = WishType.MONEY
        managed.wishText = SECRET_WISH
        managed.status = BirthdayEventStatus.WISH_RECEIVED
        birthdayEventRepository.saveAndFlush(managed)

        mockMvc.perform(
            post(treasurerPath(s)).session(s.adminSession).with(csrf())
                .param("treasurerMemberId", candidate.id.toString())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(eventsPath(s)))
            .andExpect(flash().attribute("eventSuccess", "Ответственный назначен"))
            .andExpect(content().string(not(containsString(SECRET_WISH))))

        assertThat(reload(s.event.id!!).treasurerMemberId).isEqualTo(candidate.id)
    }

    @Test
    fun `ADMIN-именинник — пустая форма → flash-ошибка валидации, treasurer не сохранён`() {
        val s = setupAdminBirthday()

        mockMvc.perform(
            post(treasurerPath(s)).session(s.adminSession).with(csrf())
                .param("treasurerMemberId", "")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(eventsPath(s)))
            .andExpect(flash().attribute("eventError", "Выберите ответственного за сбор"))

        assertThat(reload(s.event.id!!).treasurerMemberId).isNull()
    }

    @Test
    fun `MEMBER → 403 на назначение treasurer'а`() {
        val s = setupAdminBirthday()
        val memberUser = createUser()
        newMember(s.ws.id!!, "Рядовой коллега", LocalDate.of(1990, 5, 5), userId = memberUser.id)
        val candidate = newMember(s.ws.id!!, "Кандидат", LocalDate.of(1990, 8, 8))

        mockMvc.perform(
            post(treasurerPath(s)).session(login(memberUser.email)).with(csrf())
                .param("treasurerMemberId", candidate.id.toString())
        )
            .andExpect(status().isForbidden())

        assertThat(reload(s.event.id!!).treasurerMemberId).isNull()
    }

    @Test
    fun `чужой workspace → 403 (не-member и ADMIN другой команды), treasurer не сохранён`() {
        val s = setupAdminBirthday()
        val candidate = newMember(s.ws.id!!, "Кандидат", LocalDate.of(1990, 8, 8))

        // Не member вообще
        val outsiderUser = createUser()
        mockMvc.perform(
            post(treasurerPath(s)).session(login(outsiderUser.email)).with(csrf())
                .param("treasurerMemberId", candidate.id.toString())
        )
            .andExpect(status().isForbidden())

        // ADMIN ДРУГОГО workspace — событие чужое (изоляция findByWorkspaceIdAndId → 403)
        val otherWs = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Чужая команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )
        val otherAdminUser = createUser()
        newMember(
            otherWs.id!!, "Чужой админ", LocalDate.of(1990, 9, 9),
            userId = otherAdminUser.id, role = WorkspaceMemberRole.ADMIN,
        )
        mockMvc.perform(
            post(treasurerPath(s)).session(login(otherAdminUser.email)).with(csrf())
                .param("treasurerMemberId", candidate.id.toString())
        )
            .andExpect(status().isForbidden())

        assertThat(reload(s.event.id!!).treasurerMemberId).isNull()
    }

    @Test
    fun `treasurer-кандидат из чужого workspace → 403, treasurer не сохранён`() {
        val s = setupAdminBirthday()
        val otherWs = createWorkspace()
        val outsiderMember = newMember(
            otherWs.id!!, "Кандидат из чужой команды", LocalDate.of(1990, 8, 8),
        )

        mockMvc.perform(
            post(treasurerPath(s)).session(s.adminSession).with(csrf())
                .param("treasurerMemberId", outsiderMember.id.toString())
        )
            .andExpect(status().isForbidden())

        assertThat(reload(s.event.id!!).treasurerMemberId).isNull()
    }

    @Test
    fun `именинник-кандидат → flash-ошибка (UI) и BirthdayMemberTreasurerException (сервис), treasurer не сохранён`() {
        val s = setupAdminBirthday() // admin сам — именинник своего события

        // UI: именинник не может быть treasurer'ом → flash-ошибка на списке
        mockMvc.perform(
            post(treasurerPath(s)).session(s.adminSession).with(csrf())
                .param("treasurerMemberId", s.adminMember.id.toString())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(eventsPath(s)))
            .andExpect(flash().attribute("eventError", BirthdayMemberTreasurerException.MESSAGE))

        assertThat(reload(s.event.id!!).treasurerMemberId).isNull()

        // Сервисный уровень (прямой вызов мимо формы) — BirthdayMemberTreasurerException
        assertThatExceptionOfType(BirthdayMemberTreasurerException::class.java)
            .isThrownBy {
                eventService.assignTreasurer(s.ws.id!!, s.event.id!!, s.adminMember.userId!!, s.adminMember.id!!)
            }
        assertThat(reload(s.event.id!!).treasurerMemberId).isNull()
    }

    // ------------------------------------------------------------------
    // resolveDefaultTreasurer: именинник исключается (латентный баг §0.2 п.2)
    // ------------------------------------------------------------------

    @Test
    fun `default-treasurer == именинник → событие создаётся с treasurer = null, другой default проставляется (регрессия M5)`() {
        val ws = createWorkspace()
        val bday = newMember(ws.id!!, "Именинник", LocalDate.of(1990, 6, 20))

        // Дефект: default-treasurer команды == именинник → treasurer НЕ проставляется
        ws.defaultTreasurerMemberId = bday.id
        workspaceRepository.saveAndFlush(ws)
        val event = eventService.createEventInternal(ws.id!!, bday.id!!, 2026)
        assertThat(reload(event.id!!).treasurerMemberId).isNull()

        // Контроль: default-treasurer ≠ именинник → проставляется как прежде (поведение M5 сохранено)
        val other = newMember(ws.id!!, "Другой казначей", LocalDate.of(1990, 10, 10))
        ws.defaultTreasurerMemberId = other.id
        workspaceRepository.saveAndFlush(ws)
        val event2 = eventService.createEventInternal(ws.id!!, bday.id!!, 2027)
        assertThat(reload(event2.id!!).treasurerMemberId).isEqualTo(other.id)
    }

    // ------------------------------------------------------------------
    // Регрессия anti-spoiler (b) + UI-блок
    // ------------------------------------------------------------------

    @Test
    fun `анти-spoiler (b) — просмотр детали своего активного события ADMIN-именинником по-прежнему 403 (регрессия)`() {
        val s = setupAdminBirthday()

        // GET детали своего активного события — 403 (управление ≠ просмотр: назначение
        // treasurer'а разрешено, просмотр деталей — нет)
        mockMvc.perform(get(eventPath(s)).session(s.adminSession))
            .andExpect(status().isForbidden())

        assertThatThrownBy { eventService.getEventDetail(s.ws.id!!, s.event.id!!, s.adminMember.userId!!) }
            .isInstanceOf(AccessDeniedException::class.java)

        // В списке своего события нет (table anti-spoiler), но нейтральный блок виден
        mockMvc.perform(get(eventsPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ваш день рождения")))
    }

    @Test
    fun `список и дашборд — нейтральный блок ADMIN-имениннику, кандидаты без именинника, без статуса и вишлиста`() {
        val s = setupAdminBirthday()
        val candidate = newMember(s.ws.id!!, "Кандидат Петя", LocalDate.of(1990, 8, 8))
        val managed = reload(s.event.id!!)
        managed.wishType = WishType.MONEY
        managed.wishText = SECRET_WISH
        managed.status = BirthdayEventStatus.WISH_RECEIVED
        birthdayEventRepository.saveAndFlush(managed)

        // Список событий: блок есть; вишлист/статус — нет; именинник (админ) не в кандидатах
        mockMvc.perform(get(eventsPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ваш день рождения")))
            .andExpect(content().string(containsString(candidate.displayName)))
            .andExpect(content().string(not(containsString(SECRET_WISH))))
            .andExpect(content().string(not(containsString("Вишлист получен"))))
            .andExpect(content().string(not(containsString(s.adminMember.displayName))))

        // Дашборд (активный workspace): тот же нейтральный блок
        mockMvc.perform(get("/dashboard").session(s.adminSession))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ваш день рождения")))
            .andExpect(content().string(containsString(candidate.displayName)))
            .andExpect(content().string(not(containsString(SECRET_WISH))))

        // MEMBER-именинник (не ADMIN) — блок НЕ рендерится (назначение доступно только ADMIN)
        val bdayMemberUser = createUser()
        val bdayMember = newMember(
            s.ws.id!!, "Рядовой именинник", LocalDate.of(1990, 12, 12), userId = bdayMemberUser.id,
        )
        eventService.createEventInternal(s.ws.id!!, bdayMember.id!!, 2026)
        mockMvc.perform(get(eventsPath(s)).session(login(bdayMemberUser.email)))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString("Ваш день рождения"))))
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн EventSettingsTest)
    // ------------------------------------------------------------------

    private class Setup(
        val ws: Workspace,
        val event: BirthdayEvent,
        val adminMember: WorkspaceMember,
        val adminSession: MockHttpSession,
    )

    /** Workspace + ADMIN-member (user), который ЯВЛЯЕТСЯ именинником своего события (дедлок §0.2 п.1). */
    private fun setupAdminBirthday(): Setup {
        val ws = createWorkspace()
        val adminUser = createUser()
        val adminMember = newMember(
            ws.id!!, "Админ Именинник", LocalDate.of(1990, 6, 20),
            userId = adminUser.id, role = WorkspaceMemberRole.ADMIN,
        )
        val event = eventService.createEventInternal(ws.id!!, adminMember.id!!, 2026)
        return Setup(ws, event, adminMember, login(adminUser.email))
    }

    private fun eventsPath(s: Setup) = "/workspaces/${s.ws.id}/events"

    private fun eventPath(s: Setup) = "/workspaces/${s.ws.id}/events/${s.event.id}"

    private fun treasurerPath(s: Setup) = "/workspaces/${s.ws.id}/events/${s.event.id}/treasurer"

    private fun reload(eventId: Long) = birthdayEventRepository.findById(eventId).orElseThrow()

    private fun createWorkspace(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                timezone = "Europe/Moscow"
            }
        )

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
                .param("password", PASSWORD)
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
        private const val SECRET_WISH = "SECRET-WISH-TEXT"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}