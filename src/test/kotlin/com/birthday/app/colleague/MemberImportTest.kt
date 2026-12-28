package com.birthday.app.colleague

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
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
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
 * Интеграционные тесты CSV-импорта коллег (PLAN.md §5 M2): валидный файл → N импортировано
 * (member + invite_token + письмо), битые строки → отчёт с номерами строк (частичный импорт),
 * превышение лимита строк → отказ, не-ADMIN → 403.
 *
 * Лимит строк понижен @TestPropertySource (csv-max-rows=3), чтобы протестовать отказ
 * без огромного файла. Паттерн — как в MemberCrudTest (реальный PostgreSQL, MockMvc, сессия).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
        "app.members.csv-max-rows=3",
    ],
)
class MemberImportTest {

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

    @Test
    fun `валидный файл - строки импортированы с invite_token и письмом`() {
        val admin = createUser("imp-admin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Импорт ${UUID.randomUUID()}")

        val csv = """
            display_name,birth_date,email
            Иван Петров,1990-05-15,ivan-${UUID.randomUUID()}@example.com
            Анна Смирнова,1985-01-01,anna-${UUID.randomUUID()}@example.com
        """.trimIndent()

        mockMvc.perform(importPost(ws.id, session, csv))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/members/import-result"))
            .andExpect(content().string(containsString("Импортировано")))

        val members = workspaceMemberRepository.findByWorkspaceId(ws.id!!)
        // admin-создатель + 2 импортированных
        assertThat(members).hasSize(3)
        val imported = members.filter { it.userId == null }
        assertThat(imported).hasSize(2)
        assertThat(imported.map { it.displayName }).containsExactlyInAnyOrder("Иван Петров", "Анна Смирнова")
        // у каждого — invite_token + invite_sent_at + роль MEMBER
        imported.forEach {
            assertThat(it.inviteToken).isNotNull()
            assertThat(it.inviteSentAt).isNotNull()
            assertThat(it.role).isEqualTo(WorkspaceMemberRole.MEMBER)
        }
    }

    @Test
    fun `битые строки - частичный импорт с отчётом по номерам строк`() {
        val admin = createUser("imp-bad-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Импорт ${UUID.randomUUID()}")
        val goodEmail = "good-${UUID.randomUUID()}@example.com"

        // строка 2 — валидна; строка 3 — пустое display_name; строка 4 — некорректная дата
        val csv = """
            display_name,birth_date,email
            Валий Коллегин,1990-05-15,$goodEmail
            ,2000-01-01,noname@example.com
            Ольга,не-дата,olga@example.com
        """.trimIndent()

        mockMvc.perform(importPost(ws.id, session, csv))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/members/import-result"))
            .andExpect(content().string(containsString("Импортировано")))
            .andExpect(content().string(containsString("Пустое display_name")))
            .andExpect(content().string(containsString("Некорректная дата")))
            .andExpect(content().string(containsString("строка 3")))
            .andExpect(content().string(containsString("строка 4")))

        // валидная строка импортирована, битые — пропущены
        val members = workspaceMemberRepository.findByWorkspaceId(ws.id!!)
        assertThat(members).hasSize(2) // admin + 1 валидный
        assertThat(members.mapNotNull { it.email }).contains(goodEmail)
        assertThat(members.mapNotNull { it.email }).doesNotContain("olga@example.com")
    }

    @Test
    fun `превышение лимита строк - отказ импорта`() {
        val admin = createUser("imp-limit-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Импорт ${UUID.randomUUID()}")

        // csv-max-rows=3 (см. @TestPropertySource); 5 строк данных → отказ всего импорта
        val rows = (1..5).joinToString("\n") { "Коллега $it,1990-05-15,c$it-${UUID.randomUUID()}@example.com" }
        val csv = "display_name,birth_date,email\n$rows"

        mockMvc.perform(importPost(ws.id, session, csv))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/members/import-result"))
            .andExpect(content().string(containsString("Слишком много строк")))

        // ничего не импортировано (только admin-создатель)
        assertThat(workspaceMemberRepository.findByWorkspaceId(ws.id!!)).hasSize(1)
    }

    @Test
    fun `импорт не-ADMIN - 403`() {
        val admin = createUser("imp-admin2-${UUID.randomUUID()}@example.com")
        val memberUser = createUser("imp-member-${UUID.randomUUID()}@example.com")
        val sessionAdmin = login(admin.email)
        val ws = createWorkspace(sessionAdmin, "Импорт ${UUID.randomUUID()}")

        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                userId = memberUser.id
                displayName = "Рядовой"
                role = WorkspaceMemberRole.MEMBER
                birthDate = BIRTH_DATE
                email = memberUser.email
            }
        )
        val sessionMember = login(memberUser.email)

        val csv = "display_name,birth_date,email\nКоллега,1990-05-15,x-${UUID.randomUUID()}@example.com"
        mockMvc.perform(importPost(ws.id, sessionMember, csv))
            .andExpect(status().isForbidden())

        // admin-создатель + memberUser (рядовой); импорт не-ADMIN не добавил никого
        assertThat(workspaceMemberRepository.findByWorkspaceId(ws.id!!)).hasSize(2)
    }

    @Test
    fun `файл только с заголовком - 0 импортировано`() {
        val admin = createUser("imp-empty-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Импорт ${UUID.randomUUID()}")

        // Валидный заголовок, но нет строк данных → 0 импортировано, отчёт рендерится
        mockMvc.perform(importPost(ws.id, session, "display_name,birth_date,email"))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/members/import-result"))
            .andExpect(content().string(containsString("Импортировано")))

        assertThat(workspaceMemberRepository.findByWorkspaceId(ws.id!!)).hasSize(1) // только admin
    }

    @Test
    fun `пустые строки в файле - отчёт показывает оригинальные номера строк (MINOR-2)`() {
        val admin = createUser("imp-blank-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Импорт ${UUID.randomUUID()}")
        val goodEmail = "good-blank-${UUID.randomUUID()}@example.com"

        // Позиции строк файла: 1 — заголовок; 2 — валидная; 3 — ПУСТАЯ; 4 — битая
        // (пустое display_name). Отчёт обязан показать оригинальный номер строки 4,
        // а не «сжатый» 3 (баг MINOR-2: нумерация по списку без пустых строк).
        val csv = "display_name,birth_date,email\n" +
            "Валий Коллегин,1990-05-15,$goodEmail\n" +
            "\n" +
            ",2000-01-01,noname@example.com"

        mockMvc.perform(importPost(ws.id, session, csv))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/members/import-result"))
            .andExpect(content().string(containsString("Импортировано")))
            .andExpect(content().string(containsString("Пустое display_name")))
            .andExpect(content().string(containsString("строка 4")))

        // валидная строка импортирована, битая пропущена
        val members = workspaceMemberRepository.findByWorkspaceId(ws.id!!)
        assertThat(members).hasSize(2) // admin + 1 валидный
        assertThat(members.mapNotNull { it.email }).contains(goodEmail)
        assertThat(members.mapNotNull { it.email }).doesNotContain("noname@example.com")
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun importPost(workspaceId: Long?, session: MockHttpSession, csv: String) =
        multipart("/workspaces/$workspaceId/members/import")
            .file(MockMultipartFile("file", "members.csv", "text/csv", csv.toByteArray(Charsets.UTF_8)))
            .session(session)
            .with(csrf())

    private fun createUser(email: String): User =
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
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

    private fun createWorkspace(session: MockHttpSession, name: String): Workspace {
        mockMvc.perform(
            post("/workspaces/new").session(session).with(csrf())
                .param("name", name)
                .param("birthDate", BIRTH_DATE.toString())
        ).andExpect(status().is3xxRedirection())
        return workspaceRepository.findAll().single { it.name == name }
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
