package com.birthday.app.tenant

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
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.view
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Интеграционные тесты workspace (PLAN.md §5 M1.3, §6 сценарий 1, §7, §13.6/§13.8):
 * создание команды (workspace + создатель-ADMIN + invite_code + активный workspace в
 * сессии и users.last_active_workspace_id), валидация формы, изоляция (чужой workspace
 * → 403, в списках — только свои), переключение, dangling last_active_workspace_id
 * (fallback через сессию; GET-путь в БД не пишет — поле чинится мутациями, MINOR-1),
 * role-gating invite_code (только ADMIN видит код, MINOR-6), правила доступа и
 * defaultSuccessUrl(false).
 *
 * Паттерн — как в LoginTest: реальный PostgreSQL (Testcontainers), MockMvc, логин
 * через POST /login → серверная сессия. Rate-limit публичных форм приподнят свойства
 * @TestPropertySource, чтобы лимиты не перемешивались с другими тестовыми классами
 * (механика лимитов — отдельный RateLimitTest).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.register-per-minute=1000",
        "app.rate-limit.login-per-minute=1000",
        "app.rate-limit.forgot-password-per-minute=1000",
    ],
)
class WorkspaceFlowTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var workspaceService: WorkspaceService

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        // Порядок важен из-за FK: workspace_members → workspaces → users
        // (workspaces.default_treasurer_member_id → workspace_members, ON DELETE SET NULL).
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Создание команды
    // ------------------------------------------------------------------

    @Test
    fun `создание - успех, workspace с defaults, создатель ADMIN с ДР, invite_code, активный workspace`() {
        val email = "creator-${UUID.randomUUID()}@example.com"
        val user = createUser(email, fullName = "Иван Петров")
        val session = login(email)

        createWorkspace(session, "  Команда мечты  ")

        val ws = workspaceOf(user)
        // name тримится
        assertThat(ws.name).isEqualTo("Команда мечты")
        // defaults из схемы (§4.2 / V2)
        assertThat(ws.defaultAmount).isEqualTo(500)
        assertThat(ws.askWishDaysBefore).isEqualTo(21)
        assertThat(ws.startFundraisingDaysBefore).isEqualTo(7)
        assertThat(ws.timezone).isEqualTo("Europe/Moscow")
        assertThat(ws.defaultTreasurerMemberId).isNull()
        assertThat(ws.paymentMethodType).isEqualTo(PaymentMethodType.PHONE_SBP)
        assertThat(ws.createdAt).isNotNull()

        // invite_code: ≥16 символов, URL-safe, уникален (проверяется в отдельном тесте)
        assertThat(ws.inviteCode.length).isGreaterThanOrEqualTo(16)
        assertThat(ws.inviteCode.matches(Regex("^[A-Za-z0-9_-]+$"))).isTrue()
        assertThat(workspaceRepository.existsByInviteCode(ws.inviteCode)).isTrue()

        // создатель — member с ролью ADMIN, ДР и email из аккаунта
        val member = workspaceMemberRepository.findByWorkspaceId(ws.id!!).single()
        assertThat(member.userId).isEqualTo(user.id)
        assertThat(member.role).isEqualTo(WorkspaceMemberRole.ADMIN)
        assertThat(member.birthDate).isEqualTo(LocalDate.of(1990, 5, 15))
        assertThat(member.email).isEqualTo(email)
        assertThat(member.displayName).isEqualTo("Иван Петров")

        // активный workspace: ключ сессии + дубль в users.last_active_workspace_id (§13.6)
        assertThat(session.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE))
            .isEqualTo(ws.id)
        assertThat(reloadUser(user).lastActiveWorkspaceId).isEqualTo(ws.id)

        // дашборд рендерит карточку активного workspace
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("user/dashboard"))
            .andExpect(content().string(containsString("Команда мечты")))
            .andExpect(content().string(containsString(ws.inviteCode)))
            .andExpect(model().attribute("memberCount", 1))
    }

    @Test
    fun `создание - displayName fallback (без fullName → дефолт), invite_code уникальны между командами`() {
        val email = "multi-${UUID.randomUUID()}@example.com"
        val user = createUser(email) // fullName = null
        val session = login(email)

        createWorkspace(session, "Команда А-${UUID.randomUUID()}")
        createWorkspace(session, "Команда Б-${UUID.randomUUID()}")

        val members = workspaceMemberRepository.findByUserId(user.id!!)
        assertThat(members).hasSize(2)
        assertThat(members.map { it.role }).containsOnly(WorkspaceMemberRole.ADMIN)
        assertThat(members.map { it.displayName })
            .containsOnly(WorkspaceService.DEFAULT_CREATOR_DISPLAY_NAME)

        val all = workspaceService.listWorkspacesForUser(user.id!!)
        assertThat(all).hasSize(2)
        val codes = all.map { it.inviteCode }
        assertThat(codes).doesNotHaveDuplicates()
        codes.forEach {
            assertThat(it.length).isGreaterThanOrEqualTo(16)
            assertThat(it.matches(Regex("^[A-Za-z0-9_-]+$"))).isTrue()
        }

        // вторая команда после создания — активная (создание всегда активирует)
        val active = workspaceService.getActiveWorkspace(user.id!!, session)
        assertThat(active?.id).isEqualTo(all.maxOf { it.id!! })
    }

    // ------------------------------------------------------------------
    // Валидация формы
    // ------------------------------------------------------------------

    @Test
    fun `валидация - пустое name → ошибка поля, workspace не создан`() {
        val email = "v-name-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)

        mockMvc.perform(
            post("/workspaces/new").session(session).with(csrf())
                .param("name", "")
                .param("birthDate", "1990-05-15")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/workspaces/new"))
            .andExpect(model().attributeHasFieldErrors("form", "name"))
            .andExpect(content().string(containsString("Укажите название команды")))

        assertThat(workspaceRepository.count()).isZero()
    }

    @Test
    fun `валидация - ДР в будущем → ошибка поля`() {
        val email = "v-future-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)

        val future = LocalDate.now().plusDays(1).toString()
        mockMvc.perform(
            post("/workspaces/new").session(session).with(csrf())
                .param("name", "Команда")
                .param("birthDate", future)
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/workspaces/new"))
            .andExpect(model().attributeHasFieldErrors("form", "birthDate"))
            .andExpect(content().string(containsString("не может быть в будущем")))

        assertThat(workspaceRepository.count()).isZero()
    }

    @Test
    fun `валидация - ДР слишком старый (старше 120 лет) → ошибка поля`() {
        val email = "v-old-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)

        val tooOld = LocalDate.now().minusYears(121).toString()
        mockMvc.perform(
            post("/workspaces/new").session(session).with(csrf())
                .param("name", "Команда")
                .param("birthDate", tooOld)
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/workspaces/new"))
            .andExpect(model().attributeHasFieldErrors("form", "birthDate"))
            .andExpect(content().string(containsString("Слишком старый день рождения")))

        assertThat(workspaceRepository.count()).isZero()
    }

    @Test
    fun `валидация - отсутствующая дата → ошибка NotNull`() {
        val email = "v-nodate-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)

        mockMvc.perform(
            post("/workspaces/new").session(session).with(csrf())
                .param("name", "Команда")
                // birthDate намеренно не передаём
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/workspaces/new"))
            .andExpect(model().attributeHasFieldErrors("form", "birthDate"))
            .andExpect(content().string(containsString("Укажите ваш день рождения")))

        assertThat(workspaceRepository.count()).isZero()
    }

    // ------------------------------------------------------------------
    // Изоляция (правило 1 AGENTS.md, §13.8 — без RLS)
    // ------------------------------------------------------------------

    @Test
    fun `изоляция - пользователь B видит только свои workspace'ы, активация чужого → 403`() {
        val userA = createUser("iso-a-${UUID.randomUUID()}@example.com")
        val userB = createUser("iso-b-${UUID.randomUUID()}@example.com")
        val sessionA = login(userA.email)
        val sessionB = login(userB.email)

        val nameA = "Секретная команда А-${UUID.randomUUID()}"
        val nameB = "Команда Б-${UUID.randomUUID()}"
        createWorkspace(sessionA, nameA)
        createWorkspace(sessionB, nameB)
        val wsA = workspaceOf(userA)
        val wsB = workspaceOf(userB)

        // Сервисный список B — только его workspace (никаких глобальных выборок)
        val bWorkspaces = workspaceService.listWorkspacesForUser(userB.id!!)
        assertThat(bWorkspaces).hasSize(1)
        assertThat(bWorkspaces.single().id).isEqualTo(wsB.id)

        // Дашборд B: своё имя есть, чужого нет (ни карточка, ни navbar-dropdown)
        mockMvc.perform(get("/dashboard").session(sessionB))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(nameB)))
            .andExpect(content().string(not(containsString(nameA))))

        // B активирует workspace A → 403 (AccessDeniedException из сервиса)
        mockMvc.perform(post("/workspaces/${wsA.id}/activate").session(sessionB).with(csrf()))
            .andExpect(status().isForbidden())

        // Активный B не изменился: ни сессия, ни users.last_active_workspace_id
        assertThat(sessionB.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE))
            .isEqualTo(wsB.id)
        assertThat(reloadUser(userB).lastActiveWorkspaceId).isEqualTo(wsB.id)

        // Контроль: A активирует свой — работает
        mockMvc.perform(post("/workspaces/${wsA.id}/activate").session(sessionA).with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
    }

    // ------------------------------------------------------------------
    // Переключение активного workspace (§13.6)
    // ------------------------------------------------------------------

    @Test
    fun `переключение - activate первого workspace обновляет сессию и last_active_workspace_id`() {
        val email = "switch-${UUID.randomUUID()}@example.com"
        val user = createUser(email)
        val session = login(email)

        val name1 = "Workspace-1-${UUID.randomUUID()}"
        val name2 = "Workspace-2-${UUID.randomUUID()}"
        createWorkspace(session, name1)
        val ws1 = workspaceOf(user)
        createWorkspace(session, name2)
        val ws2 = workspaceService.listWorkspacesForUser(user.id!!).single { it.id != ws1.id }
        // после создания второй команды активна она
        assertThat(session.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE))
            .isEqualTo(ws2.id)

        mockMvc.perform(post("/workspaces/${ws1.id}/activate").session(session).with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))

        assertThat(session.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE))
            .isEqualTo(ws1.id)
        assertThat(reloadUser(user).lastActiveWorkspaceId).isEqualTo(ws1.id)

        // дашборд: активный — ws1 (карточка + кнопка navbar показывают его имя)
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(name1)))
            .andExpect(model().attributeExists("activeWorkspace"))
    }

    // ------------------------------------------------------------------
    // Dangling last_active_workspace_id / ключа сессии (§5 M1: сброс/валидация)
    // ------------------------------------------------------------------

    @Test
    fun `dangling - last_active_workspace_id на чужой workspace → fallback на свой через сессию, поле не трогает`() {
        val userA = createUser("dang-a-${UUID.randomUUID()}@example.com")
        val userB = createUser("dang-b-${UUID.randomUUID()}@example.com")
        val sessionA = login(userA.email)
        val sessionB = login(userB.email)

        val nameA = "Команда А-${UUID.randomUUID()}"
        val nameB = "Команда Б-${UUID.randomUUID()}"
        createWorkspace(sessionA, nameA)
        createWorkspace(sessionB, nameB)
        val wsA = workspaceOf(userA)
        val wsB = workspaceOf(userB)

        // Руками проставляем dangling: last_active B → workspace A (B там не member)
        setLastActiveWorkspace(userB, wsA.id)

        // Новая сессия B (как после логина): ключа в сессии нет → getActiveWorkspace
        // должен отбросить dangling и fallback'нуться на первый доступный (wsB)
        val freshSessionB = login(userB.email)
        mockMvc.perform(get("/dashboard").session(freshSessionB))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(nameB)))
            .andExpect(content().string(not(containsString(nameA))))

        assertThat(freshSessionB.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE))
            .isEqualTo(wsB.id)
        // MINOR-1: GET-путь в БД НЕ пишет — dangling-поле остаётся до следующей мутации
        // (createWorkspace/activateWorkspace); корректный fallback даёт ключ сессии.
        assertThat(reloadUser(userB).lastActiveWorkspaceId).isEqualTo(wsA.id)
        // sessionA не задет
        assertThat(reloadUser(userA).lastActiveWorkspaceId).isEqualTo(wsA.id)
    }

    @Test
    fun `dangling - ключ сессии на чужой workspace → fallback на свой`() {
        val userA = createUser("sess-a-${UUID.randomUUID()}@example.com")
        val userB = createUser("sess-b-${UUID.randomUUID()}@example.com")
        val sessionA = login(userA.email)
        val sessionB = login(userB.email)

        createWorkspace(sessionA, "Команда А-${UUID.randomUUID()}")
        createWorkspace(sessionB, "Команда Б-${UUID.randomUUID()}")
        val wsA = workspaceOf(userA)
        val wsB = workspaceOf(userB)

        // Руками подменяем ключ сессии B на чужой workspace
        sessionB.setAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE, wsA.id)

        mockMvc.perform(get("/dashboard").session(sessionB))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Команда Б")))

        assertThat(sessionB.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE))
            .isEqualTo(wsB.id)
        assertThat(reloadUser(userB).lastActiveWorkspaceId).isEqualTo(wsB.id)
    }

    @Test
    fun `dangling - несуществующий workspace и нет команд → CTA создания, ключ сессии очищен`() {
        val email = "dang-none-${UUID.randomUUID()}@example.com"
        val user = createUser(email)

        // Руками: dangling на несуществующий workspace, команд нет
        setLastActiveWorkspace(user, 999_999L)

        val session = login(email)
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("У вас пока нет команды")))
            .andExpect(content().string(containsString("/workspaces/new")))

        assertThat(session.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE)).isNull()
        // MINOR-1: GET-путь в БД НЕ пишет — dangling-поле остаётся (команд нет,
        // fallback'нуться некуда); оно будет перезаписано при следующей мутации.
        assertThat(reloadUser(user).lastActiveWorkspaceId).isEqualTo(999_999L)
    }

    @Test
    fun `логин - активный workspace восстанавливается из last_active_workspace_id`() {
        val email = "restore-${UUID.randomUUID()}@example.com"
        val user = createUser(email)
        val session1 = login(email)

        createWorkspace(session1, "Команда Воссстановления-${UUID.randomUUID()}")
        val ws = workspaceOf(user)
        assertThat(reloadUser(user).lastActiveWorkspaceId).isEqualTo(ws.id)

        // Свежая сессия (как после нового логина): ключа в сессии нет,
        // но users.last_active_workspace_id валиден → восстанавливается в сессию
        val session2 = login(email)
        assertThat(session2.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE)).isNull()

        mockMvc.perform(get("/dashboard").session(session2))
            .andExpect(status().isOk())

        assertThat(session2.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE))
            .isEqualTo(ws.id)
    }

    // ------------------------------------------------------------------
    // Role-gating invite_code (ревью M1.3, MINOR-6)
    // ------------------------------------------------------------------

    @Test
    fun `дашборд - invite_code виден только ADMIN, MEMBER кода не видит`() {
        val adminEmail = "gate-admin-${UUID.randomUUID()}@example.com"
        val memberEmail = "gate-member-${UUID.randomUUID()}@example.com"
        val admin = createUser(adminEmail)
        val member = createUser(memberEmail)

        val sessionAdmin = login(adminEmail)
        val name = "Команда с инвайтом-${UUID.randomUUID()}"
        createWorkspace(sessionAdmin, name)
        val ws = workspaceOf(admin)

        // Вручную заводим MEMBER с привязанным аккаунтом (join-flow по /invite/{token} — M2)
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                userId = member.id
                displayName = "Коллега"
                role = WorkspaceMemberRole.MEMBER
                birthDate = BIRTH_DATE
                email = memberEmail
            }
        )

        // ADMIN видит invite_code на дашборде
        mockMvc.perform(get("/dashboard").session(sessionAdmin))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(ws.inviteCode)))

        // MEMBER: карточка workspace рендерится (fallback через сессию), но invite_code скрыт
        val sessionMember = login(memberEmail)
        mockMvc.perform(get("/dashboard").session(sessionMember))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(name)))
            .andExpect(content().string(not(containsString(ws.inviteCode))))
        assertThat(sessionMember.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE))
            .isEqualTo(ws.id)
    }

    // ------------------------------------------------------------------
    // Правила доступа и defaultSuccessUrl(false)
    // ------------------------------------------------------------------

    @Test
    fun `доступ - страница создания команды и POST activate без аутентификации → 302 на login`() {
        mockMvc.perform(get("/workspaces/new"))
            .andExpect(status().is3xxRedirection())
            .andExpect { result -> assertThat(result.response.redirectedUrl).endsWith("/login") }

        mockMvc.perform(post("/workspaces/1/activate").with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect { result -> assertThat(result.response.redirectedUrl).endsWith("/login") }
    }

    @Test
    fun `defaultSuccessUrl false - логин возвращает на сохранённый запрос, а не на дашборд`() {
        val email = "saved-${UUID.randomUUID()}@example.com"
        createUser(email)

        // До логина запрашиваем защищённую страницу → saved request в сессии
        val session = MockHttpSession()
        mockMvc.perform(get("/workspaces/new").session(session))
            .andExpect(status().is3xxRedirection())
            .andExpect { result -> assertThat(result.response.redirectedUrl).endsWith("/login") }

        // Логин в ЭТУ сессию → редирект на сохранённый /workspaces/new
        // (с alwaysUse=true был бы /dashboard). Spring Security 6.4+ добавляет к
        // redirect-URL сохранённого запроса параметр `continue` — RequestCache
        // читает кэш сессии только при его наличии (см. migration guide 6.4).
        mockMvc.perform(
            post("/login").session(session).with(csrf())
                .param("username", email)
                .param("password", PASSWORD)
        )
            .andExpect(status().is3xxRedirection())
            .andExpect { result -> assertThat(result.response.redirectedUrl).endsWith("/workspaces/new?continue") }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun createUser(email: String, fullName: String? = null): User =
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                this.fullName = fullName
                emailVerified = false
                consentGivenAt = Instant.now()
            }
        )

    private fun reloadUser(user: User): User = userRepository.findById(user.id!!).orElseThrow()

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

    private fun createWorkspace(session: MockHttpSession, name: String, birthDate: LocalDate = BIRTH_DATE) {
        mockMvc.perform(
            post("/workspaces/new").session(session).with(csrf())
                .param("name", name)
                .param("birthDate", birthDate.toString())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
    }

    private fun workspaceOf(user: User): Workspace {
        val workspaces = workspaceService.listWorkspacesForUser(user.id!!)
        assertThat(workspaces).isNotEmpty()
        return workspaces.single()
    }

    /**
     * Прямая мутация `users.last_active_workspace_id` (для dangling-тестов).
     * Без @Transactional у теста сущность после findById DETACHED — мутация поля
     * сама по себе не персистится, нужен save (merge) с фиксацией.
     */
    private fun setLastActiveWorkspace(user: User, workspaceId: Long?) {
        val detached = reloadUser(user)
        detached.lastActiveWorkspaceId = workspaceId
        userRepository.saveAndFlush(detached)
    }

    companion object {
        const val PASSWORD = "password123"
        val BIRTH_DATE: LocalDate = LocalDate.of(1990, 5, 15)

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
