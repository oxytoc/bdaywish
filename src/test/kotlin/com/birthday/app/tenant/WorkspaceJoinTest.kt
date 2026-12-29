package com.birthday.app.tenant

import com.birthday.app.config.MutableClock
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
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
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
import java.util.UUID

/**
 * Интеграционные тесты присоединения к команде по invite-коду (`GET/POST /join`):
 * успешное присоединение (member с ролью MEMBER, user_id, email, ДР и именем из учётной
 * записи; редирект на дашборд + flash), displayName по умолчанию без `full_name`,
 * неверный/пустой код, отсутствие согласия, день рождения в будущем и слишком старый,
 * уже существующее членство, занятый email в команде (уникат `(workspace_id, email)`),
 * лимит попыток на пользователя (шестая за минуту — дружелюбное сообщение, после окна —
 * успех), анонимный GET → вход и доступность формы участнику команды.
 *
 * Часы — @Primary [MutableClock]: детерминированное sliding-окно лимита попыток
 * (advanceSeconds вместо sleep), паттерн WorkspaceSyncTest.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class WorkspaceJoinTest {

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

    @Autowired
    private lateinit var clock: MutableClock

    @TestConfiguration
    class Config {
        @Bean
        @Primary
        fun joinClock(): MutableClock = MutableClock(BASE_INSTANT)
    }

    @BeforeEach
    fun cleanDb() {
        clock.setTo(BASE_INSTANT)
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Успешное присоединение
    // ------------------------------------------------------------------

    @Test
    fun `join — верный код — member создан (MEMBER, user_id, email, ДР, имя из учётной записи), редирект + flash`() {
        val s = setup()
        val user = createUser(fullName = "Иван Петров")
        val session = login(user.email)

        mockMvc.perform(joinRequest(session, s.ws.inviteCode, "1992-03-15"))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))

        val member = workspaceMemberRepository.findByUserId(user.id!!).single()
        assertThat(member.workspaceId).isEqualTo(s.ws.id)
        assertThat(member.role).isEqualTo(WorkspaceMemberRole.MEMBER)
        assertThat(member.userId).isEqualTo(user.id)
        assertThat(member.email).isEqualTo(user.email)
        assertThat(member.birthDate).isEqualTo(LocalDate.of(1992, 3, 15))
        assertThat(member.displayName).isEqualTo("Иван Петров")
        // Участник сразу заявлен (аккаунт есть) — инвайт-токен и письмо не нужны.
        assertThat(member.inviteToken).isNull()

        val html = dashboardHtml(session)
        assertThat(html).contains("Вы присоединились к команде ${s.ws.name}")
    }

    @Test
    fun `join — fullName не задан — displayName по умолчанию, лишние ПДн не запрашиваются`() {
        val s = setup()
        val user = createUser(fullName = null)

        mockMvc.perform(joinRequest(login(user.email), s.ws.inviteCode, "1990-01-01"))
            .andExpect(status().is3xxRedirection())

        val member = workspaceMemberRepository.findByUserId(user.id!!).single()
        assertThat(member.displayName).isEqualTo("Участник команды")
    }

    @Test
    fun `join — код с пробелами по краям — находится (копируют вместе с пробелом)`() {
        val s = setup()
        val user = createUser()

        mockMvc.perform(joinRequest(login(user.email), " ${s.ws.inviteCode} ", "1990-01-01"))
            .andExpect(status().is3xxRedirection())

        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).hasSize(1)
    }

    // ------------------------------------------------------------------
    // Ошибки: код, согласие, день рождения
    // ------------------------------------------------------------------

    @Test
    fun `join — неверный код — дружественная ошибка, member не создан`() {
        val s = setup()
        val user = createUser()

        mockMvc.perform(
            post("/join").session(login(user.email)).with(csrf())
                .param("inviteCode", "нет-такого-кода")
                .param("birthDate", "1990-01-01")
                .param("consent", "on"),
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Команда с таким кодом не найдена")))

        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).isEmpty()
    }

    @Test
    fun `join — пустой код — ошибка поля, member не создан`() {
        val s = setup()
        val user = createUser()

        mockMvc.perform(
            post("/join").session(login(user.email)).with(csrf())
                .param("inviteCode", "")
                .param("birthDate", "1990-01-01")
                .param("consent", "on"),
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Укажите код приглашения")))

        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).isEmpty()
    }

    @Test
    fun `join — согласие не дано — ошибка поля, member не создан`() {
        val s = setup()
        val user = createUser()

        mockMvc.perform(
            post("/join").session(login(user.email)).with(csrf())
                .param("inviteCode", s.ws.inviteCode)
                .param("birthDate", "1990-01-01"),
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Необходимо согласие на обработку ПДн")))

        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).isEmpty()
    }

    @Test
    fun `join — день рождения в будущем — ошибка поля, member не создан`() {
        val s = setup()
        val user = createUser()

        mockMvc.perform(joinRequest(login(user.email), s.ws.inviteCode, "2099-01-01"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("День рождения не может быть в будущем")))

        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).isEmpty()
    }

    @Test
    fun `join — слишком старый день рождения — ошибка возрастной границы, member не создан`() {
        val s = setup()
        val user = createUser()

        mockMvc.perform(joinRequest(login(user.email), s.ws.inviteCode, "1890-01-01"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Слишком старый день рождения")))

        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).isEmpty()
    }

    @Test
    fun `join — день рождения не указан — ошибка поля`() {
        val s = setup()
        val user = createUser()

        mockMvc.perform(
            post("/join").session(login(user.email)).with(csrf())
                .param("inviteCode", s.ws.inviteCode)
                .param("consent", "on"),
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Укажите ваш день рождения")))

        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).isEmpty()
    }

    // ------------------------------------------------------------------
    // Членство и email: дубли
    // ------------------------------------------------------------------

    @Test
    fun `join — пользователь уже участник команды — дружественная ошибка, дубля member нет`() {
        val s = setup()
        val user = createUser()
        newMember(s.ws.id!!, "Старая запись", LocalDate.of(1990, 1, 1), userId = user.id)

        mockMvc.perform(joinRequest(login(user.email), s.ws.inviteCode, "1990-01-01"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Вы уже участник этой команды")))

        assertThat(workspaceMemberRepository.findByWorkspaceId(s.ws.id!!)).hasSize(2) // админ + участник
        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).hasSize(1)
    }

    @Test
    fun `join — email уже занят в команде — дружественная ошибка, member не создан`() {
        val s = setup()
        val user = createUser(email = "zanyatyy@example.com")
        // Коллега заведена админом по email до регистрации участника (user_id = null).
        newMember(s.ws.id!!, "Коллега до регистрации", LocalDate.of(1988, 8, 8), email = user.email)

        mockMvc.perform(joinRequest(login(user.email), s.ws.inviteCode, "1990-01-01"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("уже есть участник с вашим email")))

        assertThat(workspaceMemberRepository.findByWorkspaceId(s.ws.id!!)).hasSize(2)
        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).isEmpty()
    }

    // ------------------------------------------------------------------
    // Лимит попыток
    // ------------------------------------------------------------------

    @Test
    fun `join — превышение лимита попыток — дружелюбное сообщение, member не создан, после окна — успех`() {
        val s = setup()
        val user = createUser()
        val session = login(user.email)

        // Пять попыток с неверным кодом — лимит (5/мин на пользователя) ещё не исчерпан.
        repeat(5) {
            mockMvc.perform(joinRequest(session, "мусор-$it", "1990-01-01"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Команда с таким кодом не найдена")))
        }

        // Шестая попытка в том же окне — лимит, даже с верным кодом; member не создан.
        mockMvc.perform(joinRequest(session, s.ws.inviteCode, "1990-01-01"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Слишком много попыток подряд")))
        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).isEmpty()

        // После истечения окна — успешное присоединение.
        clock.advanceSeconds(61)
        mockMvc.perform(joinRequest(session, s.ws.inviteCode, "1990-01-01"))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
        assertThat(workspaceMemberRepository.findByUserId(user.id!!)).hasSize(1)
    }

    @Test
    fun `join — лимит пер-пользовательский — другой аккаунт не наследует бакет`() {
        val s = setup()
        val first = createUser()
        val second = createUser()
        val firstSession = login(first.email)

        repeat(5) {
            mockMvc.perform(joinRequest(firstSession, "мусор-$it", "1990-01-01"))
                .andExpect(status().isOk())
        }

        mockMvc.perform(joinRequest(login(second.email), s.ws.inviteCode, "1990-01-01"))
            .andExpect(status().is3xxRedirection())
        assertThat(workspaceMemberRepository.findByUserId(second.id!!)).hasSize(1)
        assertThat(workspaceMemberRepository.findByUserId(first.id!!)).isEmpty()
    }

    // ------------------------------------------------------------------
    // Доступ к форме
    // ------------------------------------------------------------------

    @Test
    fun `GET join анонимно — редирект на страницу входа`() {
        val result = mockMvc.perform(get("/join"))
            .andExpect(status().is3xxRedirection())
            .andReturn()

        assertThat(result.response.redirectedUrl).contains("/login")
    }

    @Test
    fun `GET join — участник команды видит форму (присоединиться можно ещё в одну команду)`() {
        val s = setup()
        val user = createUser()
        newMember(s.ws.id!!, "Участник", LocalDate.of(1990, 1, 1), userId = user.id)

        val html = mockMvc.perform(get("/join").session(login(user.email)))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        assertThat(html).contains("Присоединиться к команде")
        assertThat(html).contains("name=\"inviteCode\"")
        assertThat(html).contains("name=\"birthDate\"")
        assertThat(html).contains("name=\"consent\"")
    }

    // ------------------------------------------------------------------
    // Тултип и копирование invite-кода (дашборд / настройки команды)
    // ------------------------------------------------------------------

    @Test
    fun `дашборд — ADMIN видит invite-код с тултипом и кнопкой копирования`() {
        val s = setup()

        val html = mockMvc.perform(get("/dashboard").session(s.adminSession))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        assertThat(html).contains(s.ws.inviteCode)
        assertThat(html).contains("data-tip=\"Код приглашения в команду")
        assertThat(html).contains("data-copy-target=\"invite-code\"")
        assertThat(html).contains("/js/clipboard.js")
    }

    @Test
    fun `настройки команды — invite-код с тултипом и кнопкой копирования`() {
        val s = setup()

        val html = mockMvc.perform(get("/workspaces/${s.ws.id}/settings").session(s.adminSession))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        assertThat(html).contains(s.ws.inviteCode)
        assertThat(html).contains("data-tip=\"Код приглашения в команду")
        assertThat(html).contains("data-copy-target=\"invite-code\"")
        assertThat(html).contains("/js/clipboard.js")
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн WorkspaceSyncTest)
    // ------------------------------------------------------------------

    private class Setup(val ws: Workspace, val adminSession: MockHttpSession)

    /** Команда с invite-кодом и админом (сам админ в этих тестах не участвует в join). */
    private fun setup(): Setup {
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                timezone = "Europe/Moscow"
            },
        )
        val adminUser = createUser()
        newMember(ws.id!!, "Админ команды", LocalDate.of(1990, 1, 10), userId = adminUser.id, role = WorkspaceMemberRole.ADMIN)
        return Setup(ws, login(adminUser.email))
    }

    private fun joinRequest(session: MockHttpSession, inviteCode: String, birthDate: String) =
        post("/join").session(session).with(csrf())
            .param("inviteCode", inviteCode)
            .param("birthDate", birthDate)
            .param("consent", "on")

    private fun dashboardHtml(session: MockHttpSession): String =
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

    private fun createUser(email: String? = null, fullName: String? = "Пользователь Тест"): User =
        userRepository.saveAndFlush(
            User().apply {
                this.email = email ?: "user-${UUID.randomUUID().toString().take(8)}@example.com"
                this.fullName = fullName
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = true
                consentGivenAt = Instant.now()
            },
        )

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

    private fun newMember(
        workspaceId: Long,
        displayName: String,
        birthDate: LocalDate,
        userId: Long? = null,
        email: String? = null,
        role: WorkspaceMemberRole = WorkspaceMemberRole.MEMBER,
    ): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.userId = userId
                this.displayName = displayName
                this.birthDate = birthDate
                this.role = role
                this.email = email ?: "member-${UUID.randomUUID().toString().take(8)}@example.com"
            },
        )

    companion object {
        const val PASSWORD = "password123"

        /** 10.06.2026 10:00 MSK — фиксированное время тестов (sliding-окно лимита попыток). */
        val BASE_INSTANT: Instant = Instant.parse("2026-06-10T07:00:00Z")

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
