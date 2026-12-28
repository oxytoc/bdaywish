package com.birthday.app.colleague

import com.birthday.app.colleague.dto.MemberEditForm
import com.birthday.app.colleague.dto.MemberRow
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
 * Интеграционные тесты CRUD коллег (PLAN.md §5 M2, §6 сценарий 1, §13.1): добавление с
 * invite_token/invite_sent_at/нормализацией email, аттестация «не против» (152-ФЗ), дубль email
 * в workspace, роль-гейтинг (MEMBER → 403), список/правка/удаление (только члены, чужой → 403),
 * хранение ДР 29 февраля (LocalDate round-trip) и изоляция между workspace (правило 1 AGENTS.md).
 *
 * Паттерн — как в WorkspaceFlowTest: реальный PostgreSQL (Testcontainers), MockMvc, логин через
 * POST /login → серверная сессия; создание команды через POST /workspaces/new. Rate-limit
 * приподнят @TestPropertySource (много POST'ов класса).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.register-per-minute=1000",
        "app.rate-limit.login-per-minute=1000",
        "app.rate-limit.forgot-password-per-minute=1000",
        "app.rate-limit.invite-per-minute=1000",
    ],
)
class MemberCrudTest {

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
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Добавление коллеги
    // ------------------------------------------------------------------

    @Test
    fun `добавление - member создан с invite_token (≥128 бит), invite_sent_at, email lowercase`() {
        val admin = createUser("admin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда ${UUID.randomUUID()}")

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(session).with(csrf())
                .param("displayName", "Пётр Петров")
                .param("birthDate", "1990-05-15")
                .param("email", "Petr@Example.COM") // регистр → нормализация в lowercase
                .param("notifyChannels", "EMAIL")
                .param("notifyChannels", "VK")
                .param("attested", "true")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/workspaces/${ws.id}/members"))

        val member = workspaceMemberRepository.findByWorkspaceId(ws.id!!).single { it.email != admin.email }
        assertThat(member.displayName).isEqualTo("Пётр Петров")
        assertThat(member.birthDate).isEqualTo(LocalDate.of(1990, 5, 15))
        // email нормализован (trim + lowercase)
        assertThat(member.email).isEqualTo("petr@example.com")
        // invite_token: ≥128 бит (16 байт → Base64url без padding = 22 символа), URL-safe
        assertThat(member.inviteToken).isNotNull()
        assertThat(member.inviteToken!!.length).isGreaterThanOrEqualTo(22)
        assertThat(member.inviteToken!!.matches(Regex("^[A-Za-z0-9_-]+$"))).isTrue()
        assertThat(member.inviteSentAt).isNotNull()
        // каналы
        assertThat(member.notifyChannels).containsExactly("EMAIL", "VK")
        // не активирован
        assertThat(member.userId).isNull()
        assertThat(member.role).isEqualTo(WorkspaceMemberRole.MEMBER)
    }

    @Test
    fun `добавление - invite_token уникален между несколькими member'ами`() {
        val admin = createUser("admin2-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда ${UUID.randomUUID()}")

        repeat(3) { i ->
            mockMvc.perform(
                post("/workspaces/${ws.id}/members/new").session(session).with(csrf())
                    .param("displayName", "Коллега $i")
                    .param("birthDate", "1990-05-15")
                    .param("email", "colleague$i-${UUID.randomUUID()}@example.com")
                    .param("attested", "true")
            ).andExpect(status().is3xxRedirection())
        }

        val tokens = workspaceMemberRepository.findByWorkspaceId(ws.id!!)
            .mapNotNull { it.inviteToken }
        assertThat(tokens).doesNotHaveDuplicates()
        assertThat(tokens).hasSize(3)
    }

    @Test
    fun `добавление - без аттестации «не против» ошибка поля, member не создан`() {
        val admin = createUser("admin3-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда ${UUID.randomUUID()}")
        val before = workspaceMemberRepository.findByWorkspaceId(ws.id!!).size

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(session).with(csrf())
                .param("displayName", "Без аттестации")
                .param("birthDate", "1990-05-15")
                .param("email", "noattest-${UUID.randomUUID()}@example.com")
                // attested НЕ передан (= false)
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("form", "attested"))
            .andExpect(content().string(containsString("не против быть добавленным")))

        assertThat(workspaceMemberRepository.findByWorkspaceId(ws.id!!)).hasSize(before)
    }

    @Test
    fun `добавление - дубль email в той же workspace ошибка, member не создан`() {
        val admin = createUser("admin4-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда ${UUID.randomUUID()}")
        val email = "dup-${UUID.randomUUID()}@example.com"

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(session).with(csrf())
                .param("displayName", "Первый").param("birthDate", "1990-05-15")
                .param("email", email).param("attested", "true")
        ).andExpect(status().is3xxRedirection())

        // Тот же email (другой регистр) → ошибка поля email
        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(session).with(csrf())
                .param("displayName", "Второй").param("birthDate", "1991-05-15")
                .param("email", email.uppercase()).param("attested", "true")
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("form", "email"))
            .andExpect(content().string(containsString("Этот email уже в команде")))

        assertThat(workspaceMemberRepository.findByWorkspaceId(ws.id!!))
            .filteredOn { it.email == email.lowercase() }.hasSize(1)
    }

    @Test
    fun `добавление - не-ADMIN (MEMBER) получает 403`() {
        val admin = createUser("admin5-${UUID.randomUUID()}@example.com")
        val member = createUser("member5-${UUID.randomUUID()}@example.com")
        val sessionAdmin = login(admin.email)
        val ws = createWorkspace(sessionAdmin, "Команда ${UUID.randomUUID()}")

        // Вручную заводим MEMBER с привязанным аккаунтом (не ADMIN)
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                userId = member.id
                displayName = "Рядовой"
                role = WorkspaceMemberRole.MEMBER
                birthDate = BIRTH_DATE
                email = member.email
            }
        )
        val sessionMember = login(member.email)

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(sessionMember).with(csrf())
                .param("displayName", "Новичок").param("birthDate", "1990-05-15")
                .param("email", "new-${UUID.randomUUID()}@example.com").param("attested", "true")
        ).andExpect(status().isForbidden())
    }

    // ------------------------------------------------------------------
    // Список / правка / удаление
    // ------------------------------------------------------------------

    @Test
    fun `список - доступен членам, чужой workspace → 403`() {
        val adminA = createUser("lista-${UUID.randomUUID()}@example.com")
        val adminB = createUser("listb-${UUID.randomUUID()}@example.com")
        val sessionA = login(adminA.email)
        val sessionB = login(adminB.email)
        val wsA = createWorkspace(sessionA, "Команда А ${UUID.randomUUID()}")
        val wsB = createWorkspace(sessionB, "Команда Б ${UUID.randomUUID()}")

        // Член A видит список своей команды
        mockMvc.perform(get("/workspaces/${wsA.id}/members").session(sessionA))
            .andExpect(status().isOk())

        // Чужой (B смотрит workspace A) → 403
        mockMvc.perform(get("/workspaces/${wsA.id}/members").session(sessionB))
            .andExpect(status().isForbidden())
    }

    @Test
    fun `список - invite_token не попадает в HTML, модель — MemberRow DTO (аудит §8-4)`() {
        val admin = createUser("row-admin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда ${UUID.randomUUID()}")

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(session).with(csrf())
                .param("displayName", "Рядовой для строк").param("birthDate", "1990-05-15")
                .param("email", "row-${UUID.randomUUID()}@example.com").param("attested", "true")
        ).andExpect(status().is3xxRedirection())
        val member = workspaceMemberRepository.findByWorkspaceId(ws.id!!).single { it.userId == null }
        val inviteToken = member.inviteToken!!

        val result = mockMvc.perform(get("/workspaces/${ws.id}/members").session(session))
            .andExpect(status().isOk())
            // invite_token (сверка с БД) и bcrypt-хэши паролей в HTML НЕ рендерятся
            // (PLAN.md §5 M8.4 / §7: токены и хэши не должны попадать в модель/HTML)
            .andExpect(content().string(not(containsString(inviteToken))))
            .andExpect(content().string(not(containsString("\$2a\$"))))
            // Поведение рендеринга сохранено (MemberRow — замена источнику данных):
            // email и имя по-прежнему видимы
            .andExpect(content().string(containsString(member.email!!)))
            .andExpect(content().string(containsString(member.displayName)))
            .andReturn()

        // Модель — view-строки MemberRow; JPA-сущности WorkspaceMember (с inviteToken/
        // inviteTokenExpiresAt/vkUserId) в модель не кладутся (соглашение AGENTS.md: DTO наружу)
        @Suppress("UNCHECKED_CAST")
        val members = result.modelAndView!!.model["members"] as List<Any>
        assertThat(members).isNotEmpty()
        assertThat(members).allMatch { it is MemberRow }
    }

    @Test
    fun `правка - ADMIN меняет данные, MEMBER → 403`() {
        val admin = createUser("edit-admin-${UUID.randomUUID()}@example.com")
        val memberUser = createUser("edit-member-${UUID.randomUUID()}@example.com")
        val sessionAdmin = login(admin.email)
        val ws = createWorkspace(sessionAdmin, "Команда ${UUID.randomUUID()}")

        // добавляем коллегу
        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(sessionAdmin).with(csrf())
                .param("displayName", "Было").param("birthDate", "1990-05-15")
                .param("email", "edit-${UUID.randomUUID()}@example.com").param("attested", "true")
        ).andExpect(status().is3xxRedirection())
        val target = workspaceMemberRepository.findByWorkspaceId(ws.id!!).single { it.userId == null }

        // ADMIN правит
        mockMvc.perform(
            post("/workspaces/${ws.id}/members/${target.id}/edit").session(sessionAdmin).with(csrf())
                .param("displayName", "Стало").param("birthDate", "1985-01-01")
                .param("email", target.email!!)
        ).andExpect(status().is3xxRedirection())
        val updated = workspaceMemberRepository.findById(target.id!!).orElseThrow()
        assertThat(updated.displayName).isEqualTo("Стало")
        assertThat(updated.birthDate).isEqualTo(LocalDate.of(1985, 1, 1))

        // MEMBER (рядовой) правит → 403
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
        mockMvc.perform(
            post("/workspaces/${ws.id}/members/${target.id}/edit").session(sessionMember).with(csrf())
                .param("displayName", "Hack").param("birthDate", "1990-05-15").param("email", "h@x.com")
        ).andExpect(status().isForbidden())
    }

    @Test
    fun `правка - GET формы предзаполняется у ADMIN, MEMBER и чужой member → 403`() {
        val admin = createUser("editget-admin-${UUID.randomUUID()}@example.com")
        val memberUser = createUser("editget-member-${UUID.randomUUID()}@example.com")
        val sessionAdmin = login(admin.email)
        val ws = createWorkspace(sessionAdmin, "Команда ${UUID.randomUUID()}")

        // Коллега с каналами уведомлений (создан через форму; каналы сохраняются в порядке отправки)
        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(sessionAdmin).with(csrf())
                .param("displayName", "Коллега для предзаполнения").param("birthDate", "1990-05-15")
                .param("email", "editget-${UUID.randomUUID()}@example.com")
                .param("notifyChannels", "EMAIL").param("notifyChannels", "VK")
                .param("attested", "true")
        ).andExpect(status().is3xxRedirection())
        val target = workspaceMemberRepository.findByWorkspaceId(ws.id!!).single { it.userId == null }

        // ADMIN → 200, форма предзаполнена данными member'а (findMemberForEdit: сущность →
        // MemberEditForm; notifyChannels — причина отдельного метода, которого нет в MemberRow)
        val result = mockMvc.perform(get("/workspaces/${ws.id}/members/${target.id}/edit").session(sessionAdmin))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/members/form"))
            .andReturn()
        val form = result.modelAndView!!.model["form"] as MemberEditForm
        assertThat(form.displayName).isEqualTo("Коллега для предзаполнения")
        assertThat(form.birthDate).isEqualTo(LocalDate.of(1990, 5, 15))
        assertThat(form.email).isEqualTo(target.email)
        assertThat(form.notifyChannels).containsExactly("EMAIL", "VK")

        // MEMBER (не ADMIN) → 403 (паттерн класса: рядовой создаётся вручную через репозиторий)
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
        mockMvc.perform(get("/workspaces/${ws.id}/members/${target.id}/edit").session(sessionMember))
            .andExpect(status().isForbidden())

        // Member из ЧУЖОГО workspace (actor — ADMIN своего ws) → 403 (изоляция, правило 1 AGENTS.md:
        // requireMemberInWorkspace отклоняет member'а вне workspace actor'а)
        val adminB = createUser("editget-adminb-${UUID.randomUUID()}@example.com")
        val sessionB = login(adminB.email)
        val wsB = createWorkspace(sessionB, "Команда Б ${UUID.randomUUID()}")
        mockMvc.perform(get("/workspaces/${wsB.id}/members/${target.id}/edit").session(sessionB))
            .andExpect(status().isForbidden())
    }

    @Test
    fun `удаление - ADMIN удаляет коллегу`() {
        val admin = createUser("del-admin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда ${UUID.randomUUID()}")

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(session).with(csrf())
                .param("displayName", "Удаляемый").param("birthDate", "1990-05-15")
                .param("email", "del-${UUID.randomUUID()}@example.com").param("attested", "true")
        ).andExpect(status().is3xxRedirection())
        val target = workspaceMemberRepository.findByWorkspaceId(ws.id!!).single { it.userId == null }

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/${target.id}/delete").session(session).with(csrf())
        ).andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/workspaces/${ws.id}/members"))

        assertThat(workspaceMemberRepository.findById(target.id!!)).isEmpty()
    }

    @Test
    fun `удаление - последний ADMIN не может удалить себя (workspace остаётся обслуживаемым, MINOR-8)`() {
        val admin = createUser("lastadmin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда ${UUID.randomUUID()}")

        // Единственный ADMIN — создатель команды (createWorkspace → ADMIN-member)
        val ownMember = workspaceMemberRepository.findByWorkspaceIdAndUserId(ws.id!!, admin.id!!)!!
        assertThat(ownMember.role).isEqualTo(WorkspaceMemberRole.ADMIN)
        assertThat(workspaceMemberRepository.countByWorkspaceIdAndRole(ws.id!!, WorkspaceMemberRole.ADMIN))
            .isEqualTo(1L)

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/${ownMember.id}/delete").session(session).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/workspaces/${ws.id}/members")) // flash-ошибка на списке

        // Member остался: workspace не без админа (иначе все requireAdmin → 403, админа не назначить)
        assertThat(workspaceMemberRepository.findById(ownMember.id!!)).isPresent()
    }

    @Test
    fun `удаление - ADMIN с другими ADMIN'ами может удалить себя (MINOR-8)`() {
        val admin = createUser("admin-a-${UUID.randomUUID()}@example.com")
        val admin2 = createUser("admin-b-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда ${UUID.randomUUID()}")

        // Второй ADMIN (UI не меняет роли — вручную через репозиторий, паттерн MemberCrudTest)
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                userId = admin2.id
                displayName = "Второй админ"
                role = WorkspaceMemberRole.ADMIN
                birthDate = BIRTH_DATE
                email = admin2.email
            }
        )

        val ownMember = workspaceMemberRepository.findByWorkspaceIdAndUserId(ws.id!!, admin.id!!)!!
        mockMvc.perform(
            post("/workspaces/${ws.id}/members/${ownMember.id}/delete").session(session).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/workspaces/${ws.id}/members"))

        // Самоудаление прошло: админ удалён, второй ADMIN остался (workspace обслуживаем)
        assertThat(workspaceMemberRepository.findById(ownMember.id!!)).isEmpty()
        assertThat(workspaceMemberRepository.findById(admin2.id!!)).isPresent()
        assertThat(workspaceMemberRepository.countByWorkspaceIdAndRole(ws.id!!, WorkspaceMemberRole.ADMIN))
            .isEqualTo(1L)
    }

    @Test
    fun `resend-invite - новый токен, старый недействителен`() {
        val admin = createUser("resend-admin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда ${UUID.randomUUID()}")

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(session).with(csrf())
                .param("displayName", "Инвайтинг").param("birthDate", "1990-05-15")
                .param("email", "resend-${UUID.randomUUID()}@example.com").param("attested", "true")
        ).andExpect(status().is3xxRedirection())
        val target = workspaceMemberRepository.findByWorkspaceId(ws.id!!).single { it.userId == null }
        val oldToken = target.inviteToken!!

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/${target.id}/resend-invite").session(session).with(csrf())
        ).andExpect(status().is3xxRedirection())

        val updated = workspaceMemberRepository.findById(target.id!!).orElseThrow()
        assertThat(updated.inviteToken).isNotNull().isNotEqualTo(oldToken)
        // старый токен больше не находится
        assertThat(workspaceMemberRepository.findByInviteToken(oldToken)).isNull()
        assertThat(workspaceMemberRepository.findByInviteToken(updated.inviteToken!!)).isNotNull()
    }

    // ------------------------------------------------------------------
    // ДР 29 февраля + изоляция
    // ------------------------------------------------------------------

    @Test
    fun `ДР 29 февраля - сохраняется и читается (LocalDate round-trip)`() {
        val admin = createUser("leap-admin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда ${UUID.randomUUID()}")

        mockMvc.perform(
            post("/workspaces/${ws.id}/members/new").session(session).with(csrf())
                .param("displayName", " Leap-близнецы").param("birthDate", "2000-02-29")
                .param("email", "leap-${UUID.randomUUID()}@example.com").param("attested", "true")
        ).andExpect(status().is3xxRedirection())

        val member = workspaceMemberRepository.findByWorkspaceId(ws.id!!).single { it.displayName.contains("Leap") }
        // 2000 — високосный год; LocalDate round-trip через БД (DATE) сохраняет 29 feb
        assertThat(member.birthDate).isEqualTo(LocalDate.of(2000, 2, 29))
    }

    @Test
    fun `изоляция - данные member'ов не текут между workspace'ами`() {
        val adminA = createUser("iso-a-${UUID.randomUUID()}@example.com")
        val adminB = createUser("iso-b-${UUID.randomUUID()}@example.com")
        val sessionA = login(adminA.email)
        val sessionB = login(adminB.email)
        val wsA = createWorkspace(sessionA, "Секретная А ${UUID.randomUUID()}")
        val wsB = createWorkspace(sessionB, "Открытая Б ${UUID.randomUUID()}")

        // В workspace A добавляем коллегу с уникальным именем
        val secretName = "Секретный коллега ${UUID.randomUUID()}"
        mockMvc.perform(
            post("/workspaces/${wsA.id}/members/new").session(sessionA).with(csrf())
                .param("displayName", secretName).param("birthDate", "1990-05-15")
                .param("email", "secret-${UUID.randomUUID()}@example.com").param("attested", "true")
        ).andExpect(status().is3xxRedirection())

        // Список B не содержит коллегу из A
        mockMvc.perform(get("/workspaces/${wsB.id}/members").session(sessionB))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString(secretName))))

        // Список A содержит
        mockMvc.perform(get("/workspaces/${wsA.id}/members").session(sessionA))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(secretName)))

        // B не может править/удалять коллегу A (чужой workspace → 403)
        val secretMember = workspaceMemberRepository.findByWorkspaceId(wsA.id!!).single { it.displayName == secretName }
        mockMvc.perform(
            post("/workspaces/${wsB.id}/members/${secretMember.id}/delete").session(sessionB).with(csrf())
        ).andExpect(status().isForbidden())
        assertThat(workspaceMemberRepository.findById(secretMember.id!!)).isPresent()
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн WorkspaceFlowTest)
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
