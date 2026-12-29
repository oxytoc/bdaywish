package com.birthday.app.tenant

import com.birthday.app.tenant.dto.NavbarWorkspaceRow
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import jakarta.servlet.RequestDispatcher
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
import org.springframework.test.web.servlet.MvcResult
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
 * Переключатель команд (M10.7): возврат в контекст страницы после activate (Referer
 * с same-origin-валидацией, fallback /dashboard), централизованная navbar-модель
 * (NavbarWorkspaceRow вместо JPA-сущности Workspace — inviteCode/реквизиты в модель
 * не попадают), регрессии: дашборд (inviteCode/timezone из собственного атрибута),
 * публичные страницы, страницы ошибок, статик-скрипт dropdown.
 *
 * Паттерн — как в WorkspaceFlowTest: реальный PostgreSQL (Testcontainers), MockMvc,
 * логин через POST /login → серверная сессия.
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
class WorkspaceSwitchContextTest {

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
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Возврат в контекст (Referer)
    // ------------------------------------------------------------------

    @Test
    fun `переключение - same-origin Referер → redirect на путь Referера (контекст сохранён)`() {
        val email = "ctx-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)
        createWorkspace(session, "Команда А-${UUID.randomUUID()}")
        val ws1 = singleWorkspace(email)
        createWorkspace(session, "Команда Б-${UUID.randomUUID()}")

        // Не-workspace-scoped путь — возвращается as-is (контекст сохранён)
        val sourcePath = "/dashboard"
        mockMvc.perform(
            post("/workspaces/${ws1.id}/activate").session(session).with(csrf())
                .header("Referer", "http://localhost$sourcePath")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(sourcePath))

        assertThat(session.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE))
            .isEqualTo(ws1.id)
    }

    @Test
    fun `переключение - workspace-scoped Referер → эквивалентная страница НОВОЙ команды`() {
        val email = "remap-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)
        createWorkspace(session, "Команда А-${UUID.randomUUID()}")
        val ws1 = singleWorkspace(email)
        createWorkspace(session, "Команда Б-${UUID.randomUUID()}")
        val ws2 = workspaceService.listWorkspacesForUser(userIdOf(email)).single { it.id != ws1.id }

        // С страницы СТАРОЙ команды (ws2) переключаемся на ws1 → редирект на эквивалент ws1,
        // а не на страницу ws2 (иначе «страница ≠ активная команда»); entity-хвосты
        // (числовой id сущности старой команды) → листинг событий новой команды
        val cases = listOf(
            "/workspaces/${ws2.id}/events" to "/workspaces/${ws1.id}/events",
            "/workspaces/${ws2.id}/members" to "/workspaces/${ws1.id}/members",
            "/workspaces/${ws2.id}" to "/workspaces/${ws1.id}",
            // entity-хвост: сущность принадлежит СТАРОЙ команде → /events новой команды
            "/workspaces/${ws2.id}/events/5/collections" to "/workspaces/${ws1.id}/events",
            "/workspaces/${ws2.id}/members/7/edit" to "/workspaces/${ws1.id}/events",
            // query отбрасывается, workspace-id маппится
            "/workspaces/${ws2.id}/events?filter=x" to "/workspaces/${ws1.id}/events",
            // не-workspace-scoped хвост / нечисловой id / цифры+мусор — as-is
            "/workspaces/abc/events" to "/workspaces/abc/events",
            "/workspaces/13extra" to "/workspaces/13extra",
        )
        for ((refererPath, expectedRedirect) in cases) {
            mockMvc.perform(
                post("/workspaces/${ws1.id}/activate").session(session).with(csrf())
                    .header("Referer", "http://localhost$refererPath")
            )
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(expectedRedirect))
        }
    }

    @Test
    fun `переключение - не-workspace-scoped Referер as-is (dashboard, profile)`() {
        val email = "asis-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)
        createWorkspace(session, "Команда А-${UUID.randomUUID()}")
        val ws1 = singleWorkspace(email)
        createWorkspace(session, "Команда Б-${UUID.randomUUID()}")

        for (path in listOf("/dashboard", "/profile", "/join")) {
            mockMvc.perform(
                post("/workspaces/${ws1.id}/activate").session(session).with(csrf())
                    .header("Referer", "http://localhost$path")
            )
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(path))
        }
    }

    @Test
    fun `переключение - чужой origin Referер → fallback на дашборд`() {
        val email = "evil-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)
        createWorkspace(session, "Команда А-${UUID.randomUUID()}")
        val ws1 = singleWorkspace(email)
        createWorkspace(session, "Команда Б-${UUID.randomUUID()}")

        mockMvc.perform(
            post("/workspaces/${ws1.id}/activate").session(session).with(csrf())
                .header("Referer", "http://evil.example.com/steal")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
    }

    @Test
    fun `переключение - без Referера, корневой и битый Referер → fallback на дашборд`() {
        val email = "noref-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)
        createWorkspace(session, "Команда А-${UUID.randomUUID()}")
        val ws1 = singleWorkspace(email)
        createWorkspace(session, "Команда Б-${UUID.randomUUID()}")

        // Без Referер
        mockMvc.perform(post("/workspaces/${ws1.id}/activate").session(session).with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))

        // Корень сайта
        mockMvc.perform(
            post("/workspaces/${ws1.id}/activate").session(session).with(csrf())
                .header("Referer", "http://localhost/")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))

        // Битый заголовок
        mockMvc.perform(
            post("/workspaces/${ws1.id}/activate").session(session).with(csrf())
                .header("Referer", "не-url%%")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
    }

    @Test
    fun `изоляция - activate чужого workspace (даже с валидным Referер) → 403`() {
        val userA = createUser("ctx-a-${UUID.randomUUID()}@example.com")
        val userB = createUser("ctx-b-${UUID.randomUUID()}@example.com")
        val sessionA = login(userA.email)
        val sessionB = login(userB.email)
        createWorkspace(sessionA, "Секретная А-${UUID.randomUUID()}")
        createWorkspace(sessionB, "Команда Б-${UUID.randomUUID()}")
        val wsA = workspaceService.listWorkspacesForUser(userA.id!!).single()

        mockMvc.perform(
            post("/workspaces/${wsA.id}/activate").session(sessionB).with(csrf())
                .header("Referer", "http://localhost/dashboard")
        )
            .andExpect(status().isForbidden())

        // Активный B не изменился
        assertThat(sessionB.getAttribute(WorkspaceService.SESSION_ATTR_ACTIVE_WORKSPACE))
            .isEqualTo(workspaceService.listWorkspacesForUser(userB.id!!).single().id)
    }

    // ------------------------------------------------------------------
    // Navbar-модель: NavbarWorkspaceRow, не Workspace ( centrally из адвайса)
    // ------------------------------------------------------------------

    @Test
    fun `navbar-модель - на auth-страницах workspaces и activeWorkspace это NavbarWorkspaceRow`() {
        val email = "row-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)
        createWorkspace(session, "Команда А-${UUID.randomUUID()}")
        createWorkspace(session, "Команда Б-${UUID.randomUUID()}")
        val rows = workspaceService.listWorkspacesForUser(userIdOf(email))

        // Дашборд и профиль — атрибуты ставит NavbarModelAdvice
        for (path in listOf("/dashboard", "/profile")) {
            mockMvc.perform(get(path).session(session))
                .andExpect(status().isOk())
                .andExpect(model().attribute("isAuthenticated", true))
                .andDo { result: MvcResult ->
                    val model = result.modelAndView!!.model
                    @Suppress("UNCHECKED_CAST")
                    val list = model.get("workspaces") as List<NavbarWorkspaceRow>
                    assertThat(list).hasSize(2)
                    assertThat(list.map { it.id }.sorted()).isEqualTo(rows.map { it.id!! }.sorted())
                    assertThat(list.map { it.name }.sorted()).isEqualTo(rows.map { it.name }.sorted())
                    assertThat(model.get("activeWorkspace")).isNotInstanceOf(Workspace::class.java)
                }
        }
    }

    @Test
    fun `navbar-модель - inviteCode и реквизиты не попадают в модель страницы профиля`() {
        val email = "leak-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)
        createWorkspace(session, "Команда А-${UUID.randomUUID()}")
        val ws = singleWorkspace(email)

        mockMvc.perform(get("/profile").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString(ws.inviteCode))))
    }

    @Test
    fun `дашборд - inviteCode и timezone рендерятся из активного workspace (регрессия)`() {
        val email = "dash-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)
        createWorkspace(session, "Команда А-${UUID.randomUUID()}")
        val ws = singleWorkspace(email)

        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Команда А")))
            .andExpect(content().string(containsString(ws.inviteCode)))
            .andExpect(content().string(containsString("Europe/Moscow")))
    }

    // ------------------------------------------------------------------
    // Регрессии: публичные страницы и страницы ошибок
    // ------------------------------------------------------------------

    @Test
    fun `публичные - login и privacy рендерятся анонимно без navbar-атрибутов`() {
        mockMvc.perform(get("/login"))
            .andExpect(status().isOk())
            .andExpect(model().attributeDoesNotExist("isAuthenticated"))
            .andExpect(model().attributeDoesNotExist("workspaces"))

        mockMvc.perform(get("/privacy"))
            .andExpect(status().isOk())
            .andExpect(model().attributeDoesNotExist("isAuthenticated"))
    }

    @Test
    fun `ошибки - страница 404 для аутентифицированного рендерится с navbar (регрессия M10 1)`() {
        val email = "err-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)
        createWorkspace(session, "Команда А-${UUID.randomUUID()}")

        mockMvc.perform(
            get("/error").session(session)
                .requestAttr(RequestDispatcher.ERROR_STATUS_CODE, 404)
        )
            .andExpect(status().isNotFound())
            .andExpect(content().string(containsString("не существует")))
            .andExpect(content().string(containsString("class=\"navbar bg-base-100"))) // реальный navbar-фрагмент, не комментарий шаблона
    }

    @Test
    fun `статик - скрипт dropdown-a11y доступен`() {
        mockMvc.perform(get("/js/dropdown-a11y.js"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("aria-expanded")))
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

    private fun createWorkspace(session: MockHttpSession, name: String) {
        mockMvc.perform(
            post("/workspaces/new").session(session).with(csrf())
                .param("name", name)
                .param("birthDate", BIRTH_DATE.toString())
        )
            .andExpect(status().is3xxRedirection())
    }

    private fun singleWorkspace(email: String): Workspace {
        val all = workspaceService.listWorkspacesForUser(userIdOf(email))
        assertThat(all).hasSize(1)
        return all.single()
    }

    private fun userIdOf(email: String): Long =
        userRepository.findByEmail(email)!!.id!!

    companion object {
        const val PASSWORD = "password123"
        val BIRTH_DATE: LocalDate = LocalDate.of(1990, 5, 15)

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
