package com.birthday.app.user

import com.birthday.app.colleague.service.MemberService
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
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
import java.time.LocalDate
import java.time.Year
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Интеграционные тесты M10c (M10.4 + M10.5 + M10.6): блок «Приглашения в команду» на
 * дашборде, удаление дубля кнопки «Выйти» и нижний футер на пользовательских страницах.
 *
 * - **10.4 приглашения:** видны ТОЛЬКО свои (email — ключ связи member'а с учёткой до claim'а);
 *   истёкшие по TTL помечаются «Ссылка устарела...» без рабочей ссылки; legacy-строки без
 *   expiry (null) не истекшие (семантика гейта claim'а); после claim блок пустеет
 *   (user_id проставляется, токен гасится); нормализация email (регистр/пробелы);
 *   несколько приглашений из разных команд; пустой блок когда приглашений нет.
 * - **10.5 дубль «Выйти»:** на дашборде форма logout ОТСУТСТВЕТ — остаётся navbar-форма
 *   (единственная кнопка «Выйти» на странице).
 * - **10.6 футер:** на /dashboard и /profile рендерится site-wide футер (правовые ссылки
 *   /terms и /privacy, © текущий год Birthday App, версия из build-info).
 *
 * Паттерн — как PayerVisibilityTest: реальный PostgreSQL (Testcontainers), MockMvc,
 * логин через POST /login → серверная сессия; rate-limit поднят под множественные логины.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
        "app.rate-limit.invite-per-minute=1000",
    ],
)
class DashboardInvitesTest {

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var memberService: MemberService
    @Autowired private lateinit var passwordEncoder: PasswordEncoder

    /**
     * Версия из build-info (M10.6) — тот же источник, что у FooterModelAdvice
     * (META-INF/build-info.properties, ключ `build.version`).
     */
    @Value("\${build.version:0.0.0}")
    private lateinit var buildVersion: String

    @BeforeEach
    fun cleanDb() {
        // Порядок важен из-за FK: members → workspaces; users — независимо (user_id SET NULL)
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // 10.4: блок «Приглашения в команду»
    // ------------------------------------------------------------------

    @Test
    fun `дашборд - видит только свои приглашения, чужие email не рендерятся`() {
        val userA = createUser()
        val userB = createUser()
        val ws1 = createWorkspace("Команда первая")
        val ws2 = createWorkspace("Команда вторая")
        newInviteMember(ws1.id!!, userA.email, "tok-a")
        newInviteMember(ws2.id!!, userB.email, "tok-b")

        val session = login(userA.email)
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(">Приглашения в команду</h2>")))
            // Своё приглашение: название команды + рабочая ссылка
            .andExpect(content().string(containsString("Команда первая")))
            .andExpect(content().string(containsString("/invite/tok-a")))
            .andExpect(content().string(containsString("Принять")))
            // Чужое приглашение (другой email): ни названия, ни токена
            .andExpect(content().string(not(containsString("Команда вторая"))))
            .andExpect(content().string(not(containsString("tok-b"))))
    }

    @Test
    fun `дашборд - истёкшие приглашения помечены без рабочей ссылки, legacy без expiry не истекшие`() {
        val user = createUser()
        val wsExpired = createWorkspace("Истёкшая команда")
        val wsLegacy = createWorkspace("Legacy команда")
        // Истёкший по TTL (V9): expiresAt < now
        newInviteMember(wsExpired.id!!, user.email, "tok-expired", expiresAt = Instant.now().minus(1, ChronoUnit.DAYS))
        // Legacy-строка до V9 без expiry (null): НЕ считается истёкшей (гейт claim'а)
        newInviteMember(wsLegacy.id!!, user.email, "tok-legacy", expiresAt = null)

        val session = login(user.email)
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Истёкшая команда")))
            .andExpect(content().string(containsString("Ссылка устарела, попросите админа выслать заново")))
            // У истёкшего инвайта НЕТ рабочей ссылки — токен в HTML не попадает
            .andExpect(content().string(not(containsString("tok-expired"))))
            // Legacy без expiry — рабочая ссылка
            .andExpect(content().string(containsString("Legacy команда")))
            .andExpect(content().string(containsString("/invite/tok-legacy")))
    }

    @Test
    fun `дашборд - после claim блок пустеет (member привязан к аккаунту, токен погашен)`() {
        val user = createUser() // consentGivenAt проставлен — claim по GET /invite/{token} без формы
        val ws = createWorkspace("Команда для claim")
        val member = newInviteMember(ws.id!!, user.email, "tok-claim")

        val session = login(user.email)
        // До claim: приглашение видно
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(">Приглашения в команду</h2>")))
            .andExpect(content().string(containsString("/invite/tok-claim")))

        // Claim: свой инвайт, вошёл, согласие есть → привязка без формы (InviteController)
        mockMvc.perform(get("/invite/tok-claim").session(session))
            .andExpect(status().isOk())

        // После claim: member привязан (user_id), токен погашен — из выборки выпал
        val after = workspaceMemberRepository.findById(member.id!!).orElseThrow()
        assertThat(after.userId).isEqualTo(user.id)
        assertThat(after.inviteToken).isNull()

        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString(">Приглашения в команду</h2>"))))
            .andExpect(content().string(not(containsString("tok-claim"))))
    }

    @Test
    fun `listPendingInvitesByEmail - нормализация email (регистр и пробелы)`() {
        val user = createUser("normalize-user@example.com")
        val ws = createWorkspace("Команда нормализации")
        // Member'ы хранят нормализованный email (инвариант записи через MemberService)
        newInviteMember(ws.id!!, "normalize-user@example.com", "tok-normalize")

        // Вход с «грязным» email (регистр + пробелы) — тот же результат, что с нормализованным
        val rows = memberService.listPendingInvitesByEmail("  NORMALIZE-USER@Example.COM  ")
        assertThat(rows).hasSize(1)
        assertThat(rows.single().workspaceName).isEqualTo("Команда нормализации")
        assertThat(rows.single().token).isEqualTo("tok-normalize")
        assertThat(rows.single().expired).isFalse()

        // Чужой email — пусто (изоляция)
        assertThat(memberService.listPendingInvitesByEmail("other-user@example.com")).isEmpty()
    }

    @Test
    fun `дашборд - несколько приглашений из разных команд, отсортированы по названию`() {
        val user = createUser()
        val wsBeta = createWorkspace("Бета")
        val wsAlpha = createWorkspace("Альфа")
        newInviteMember(wsBeta.id!!, user.email, "tok-beta")
        newInviteMember(wsAlpha.id!!, user.email, "tok-alpha")

        val session = login(user.email)
        val html = mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(">Приглашения в команду</h2>")))
            .andExpect(content().string(containsString("Бета")))
            .andExpect(content().string(containsString("Альфа")))
            .andExpect(content().string(containsString("/invite/tok-beta")))
            .andExpect(content().string(containsString("/invite/tok-alpha")))
            .andReturn().response.contentAsString

        // Детерминированный порядок блока — по названию команды («Альфа» раньше «Бета»)
        assertThat(html.indexOf("/invite/tok-alpha")).isLessThan(html.indexOf("/invite/tok-beta"))
    }

    @Test
    fun `дашборд - приглашений нет - блок не рендерится (нет members, заявленный, погашенный токен)`() {
        val user = createUser()
        val ws = createWorkspace("Команда без инвайтов")
        // Заявленный member (user_id проставлен) — не «входящее» приглашение
        newInviteMember(ws.id!!, "someone-else@example.com", "tok-claimed", userId = user.id)
        // Погашенный инвайт (токен = null после claim/resend) — не приглашение
        newInviteMember(ws.id!!, "another-else@example.com", null)

        val session = login(user.email)
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString(">Приглашения в команду</h2>"))))
            .andExpect(content().string(not(containsString("tok-claimed"))))
    }

    // ------------------------------------------------------------------
    // 10.5: дубль «Выйти» удалён
    // ------------------------------------------------------------------

    @Test
    fun `дашборд - форма logout на дашборде отсутствует, navbar-logout присутствует единственный`() {
        val user = createUser()
        val session = login(user.email)

        val html = mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            // Navbar-форма выхода (layouts/base): единственная на странице
            .andExpect(content().string(containsString("""<form action="/logout" method="post" class="inline">""")))
            .andExpect(content().string(containsString(">Выйти</button>")))
            .andReturn().response.contentAsString

        // Дубль-форма дашборда удалена: кнопка «Выйти» ровно одна (navbar),
        // старой btn-primary-формы на /logout больше нет
        assertThat(Regex(">Выйти</button>").findAll(html).toList()).hasSize(1)
        assertThat(html).doesNotContain("""class="btn btn-primary">Выйти</button>""")
    }

    // ------------------------------------------------------------------
    // 10.6: нижний футер на пользовательских страницах
    // ------------------------------------------------------------------

    @Test
    fun `дашборд и профиль - нижний футер с правовыми ссылками, годом и версией`() {
        // Guard (MINOR-2 ревью): версия реально пришла из build-info, а не дефолтная
        // заглушка — иначе ассенты ниже тавтологичны (обе стороны читают один ключ)
        assertThat(buildVersion).isNotEqualTo("0.0.0")
        val user = createUser()
        val session = login(user.email)
        val year = Year.now().value

        for (path in listOf("/dashboard", "/profile")) {
            mockMvc.perform(get(path).session(session))
                .andExpect(status().isOk())
                // Правовые ссылки (существующие страницы — 200 проверяет LegalPagesTest)
                .andExpect(content().string(containsString("""<a class="link" href="/terms">Условия использования</a>""")))
                .andExpect(content().string(containsString("""<a class="link" href="/privacy">Политика конфиденциальности</a>""")))
                // © текущий год + версия сборки (build-info)
                .andExpect(content().string(containsString("© $year Birthday App")))
                .andExpect(content().string(containsString("v$buildVersion")))
        }
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн PayerVisibilityTest)
    // ------------------------------------------------------------------

    private fun createWorkspace(name: String): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                this.name = name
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

    /** Непривязанный member с invite-токеном (входящее приглашение); expiresAt=null — legacy. */
    private fun newInviteMember(
        workspaceId: Long,
        email: String?,
        token: String?,
        expiresAt: Instant? = Instant.now().plus(7, ChronoUnit.DAYS),
        userId: Long? = null,
    ): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.userId = userId
                this.email = email
                displayName = "Коллега"
                birthDate = LocalDate.of(1990, 5, 5)
                this.inviteToken = token
                this.inviteTokenExpiresAt = expiresAt
                this.inviteSentAt = Instant.now()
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

    companion object {
        const val PASSWORD = "password123"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
