package com.birthday.app.colleague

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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.view
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Интеграционные тесты claim-flow `/invite/{token}` (PLAN.md §5 M2, §6 сценарий 2, §13.1):
 * форма активации, создание User (BCrypt, email_verified=true, consent_given_at) + привязка
 * member + погашение invite_token (одноразовость), повторное использование/невалидный токен,
 * consent=false, короткий пароль, VK-стаб (claim и профиль), и полный flow «существующий email →
 * redirect /login + saved request → привязка после логина» (defaultSuccessUrl(false)).
 *
 * Токены/member'ы создаются вручную через репозиторий (детерминированно), паттерн — как в
 * EmailVerificationTest. Rate-limit invite приподнят @TestPropertySource.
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
class MemberClaimTest {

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
    fun `валидный токен - GET показывает форму активации`() {
        val ws = createWorkspaceRaw()
        val email = "claim-${UUID.randomUUID()}@example.com"
        val token = "tok-${UUID.randomUUID()}"
        createMemberRaw(ws.id!!, email, token)

        mockMvc.perform(get("/invite/$token"))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/invite"))
            .andExpect(content().string(containsString("Активация по инвайту")))
    }

    @Test
    fun `сабмит - User создан (BCrypt, email_verified, consent), member привязан, токен погашен`() {
        val ws = createWorkspaceRaw()
        val email = "newbie-${UUID.randomUUID()}@example.com"
        val token = "tok-${UUID.randomUUID()}"
        val member = createMemberRaw(ws.id!!, email, token)
        val rawPassword = "supersecret1"

        mockMvc.perform(
            post("/invite/$token").with(csrf())
                .param("password", rawPassword)
                .param("passwordConfirm", rawPassword)
                .param("fullName", "Иванов Иван")
                .param("consent", "true")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/invite"))
            .andExpect(content().string(containsString("Вы стали членом команды")))

        val user = userRepository.findByEmail(email)
        assertThat(user).isNotNull()
        assertThat(user!!.passwordHash).isNotEqualTo(rawPassword)
        assertThat(user.passwordHash).startsWith("\$2") // BCrypt
        assertThat(user.passwordHash).hasSize(60)
        assertThat(user.emailVerified).isTrue() // ссылка на почту подтверждает владение
        assertThat(user.consentGivenAt).isNotNull() // согласие 152-ФЗ
        assertThat(user.fullName).isEqualTo("Иванов Иван")

        val updated = workspaceMemberRepository.findById(member.id!!).orElseThrow()
        assertThat(updated.userId).isEqualTo(user.id)
        assertThat(updated.inviteToken).isNull() // погашен (одноразовость)
    }

    @Test
    fun `повторное использование токена - инвайт устарел`() {
        val ws = createWorkspaceRaw()
        val email = "reuse-${UUID.randomUUID()}@example.com"
        val token = "tok-${UUID.randomUUID()}"
        createMemberRaw(ws.id!!, email, token)

        // Первый claim — успех
        mockMvc.perform(
            post("/invite/$token").with(csrf())
                .param("password", "supersecret1").param("passwordConfirm", "supersecret1")
                .param("consent", "true")
        ).andExpect(status().isOk())
            .andExpect(content().string(containsString("Вы стали членом команды")))

        // Повторный GET по тому же токену — устарел
        mockMvc.perform(get("/invite/$token"))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/invite"))
            .andExpect(content().string(containsString("Инвайт не найден или устарел")))
    }

    @Test
    fun `невалидный токен - ошибка`() {
        mockMvc.perform(get("/invite/nonexistent-token-${UUID.randomUUID()}"))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/invite"))
            .andExpect(content().string(containsString("Инвайт не найден или устарел")))
    }

    @Test
    fun `consent false - ошибка поля согласия, User не создан`() {
        val ws = createWorkspaceRaw()
        val email = "noconsent-${UUID.randomUUID()}@example.com"
        val token = "tok-${UUID.randomUUID()}"
        createMemberRaw(ws.id!!, email, token)

        mockMvc.perform(
            post("/invite/$token").with(csrf())
                .param("password", "supersecret1").param("passwordConfirm", "supersecret1")
                // consent НЕ передан (= false)
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/invite"))
            .andExpect(model().attributeHasFieldErrors("form", "consent"))
            .andExpect(content().string(containsString("Необходимо согласие на обработку ПДн")))

        assertThat(userRepository.findByEmail(email)).isNull()
    }

    @Test
    fun `пароль короче 8 символов - ошибка поля, User не создан`() {
        val ws = createWorkspaceRaw()
        val email = "shortpw-${UUID.randomUUID()}@example.com"
        val token = "tok-${UUID.randomUUID()}"
        createMemberRaw(ws.id!!, email, token)

        mockMvc.perform(
            post("/invite/$token").with(csrf())
                .param("password", "short").param("passwordConfirm", "short")
                .param("consent", "true")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/invite"))
            .andExpect(model().attributeHasFieldErrors("form", "password"))

        assertThat(userRepository.findByEmail(email)).isNull()
    }

    @Test
    fun `VK-стаб при claim - vk_user_id и разрешение сохраняются`() {
        val ws = createWorkspaceRaw()
        val email = "vkclaim-${UUID.randomUUID()}@example.com"
        val token = "tok-${UUID.randomUUID()}"
        val member = createMemberRaw(ws.id!!, email, token)

        mockMvc.perform(
            post("/invite/$token").with(csrf())
                .param("password", "supersecret1").param("passwordConfirm", "supersecret1")
                .param("consent", "true")
                .param("vkUserId", "123456789")
                .param("vkMessagesAllowed", "true")
        ).andExpect(status().isOk())
            .andExpect(content().string(containsString("Вы стали членом команды")))

        val updated = workspaceMemberRepository.findById(member.id!!).orElseThrow()
        assertThat(updated.vkUserId).isEqualTo(123456789L)
        assertThat(updated.vkMessagesAllowed).isTrue()
    }

    @Test
    fun `аутентифицированный claim - неположительный vkUserId отклоняется, member не привязан (MINOR-1)`() {
        val ws = createWorkspaceRaw()
        val email = "authvk-${UUID.randomUUID()}@example.com"
        val token = "tok-${UUID.randomUUID()}"
        val member = createMemberRaw(ws.id!!, email, token)
        // Аккаунт уже существует, но согласия ещё нет → аутентифицированная ветка = форма согласия
        createUser(email, consent = false)
        val session = login(email)

        mockMvc.perform(
            post("/invite/$token").session(session).with(csrf())
                .param("consent", "true")
                .param("vkUserId", "-5") // отрицательный ID — та же проверка, что в публичной ветке
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/invite"))
            .andExpect(model().attributeHasFieldErrors("form", "vkUserId"))
            .andExpect(content().string(containsString("VK ID должен быть положительным числом")))

        // Привязки не произошло: токен не погашен, vk_user_id не персистится
        val updated = workspaceMemberRepository.findById(member.id!!).orElseThrow()
        assertThat(updated.userId).isNull()
        assertThat(updated.inviteToken).isNotNull()
        assertThat(updated.vkUserId).isNull()
        assertThat(updated.vkMessagesAllowed).isFalse()
    }

    @Test
    fun `существующий email - redirect login + saved request + привязка после логина`() {
        val ws = createWorkspaceRaw()
        val existingEmail = "existing-${UUID.randomUUID()}@example.com"
        val token = "tok-${UUID.randomUUID()}"
        // Уже зарегистрированный пользователь (с согласием) + member с его email (не активирован)
        val existingUser = createUser(existingEmail, consent = true)
        val member = createMemberRaw(ws.id!!, existingEmail, token)

        val session = MockHttpSession()
        // 1) Неаутентифицированный GET → redirect /login (saved request сохранён)
        mockMvc.perform(get("/invite/$token").session(session))
            .andExpect(status().is3xxRedirection())
            .andExpect { result -> assertThat(result.response.redirectedUrl).endsWith("/login") }

        // 2) Логин в ту же сессию → возврат на сохранённый /invite/{token} (defaultSuccessUrl(false))
        val loginResult = mockMvc.perform(
            post("/login").session(session).with(csrf())
                .param("username", existingEmail)
                .param("password", PASSWORD)
        )
            .andExpect(status().is3xxRedirection())
            .andExpect { result -> assertThat(result.response.redirectedUrl).contains("/invite/$token") }
            .andReturn()
        val authSession = loginResult.request.getSession(false) as MockHttpSession

        // 3) Аутентифицированный GET /invite/{token} → привязка без формы (consent уже дан)
        mockMvc.perform(get("/invite/$token").session(authSession))
            .andExpect(status().isOk())
            .andExpect(view().name("auth/invite"))
            .andExpect(content().string(containsString("Вы стали членом команды")))

        val updated = workspaceMemberRepository.findById(member.id!!).orElseThrow()
        assertThat(updated.userId).isEqualTo(existingUser.id)
        assertThat(updated.inviteToken).isNull() // токен погашен
    }

    @Test
    fun `VK профиль - connectVk сохраняет vk_user_id и разрешение активного workspace`() {
        val email = "vkprofile-${UUID.randomUUID()}@example.com"
        val user = createUser(email, consent = true)
        val session = login(email)
        // создаём команду (пользователь становится ADMIN-member'ом, активный workspace ставится)
        val wsName = "Команда ${UUID.randomUUID()}"
        mockMvc.perform(
            post("/workspaces/new").session(session).with(csrf())
                .param("name", wsName).param("birthDate", BIRTH_DATE.toString())
        ).andExpect(status().is3xxRedirection())
        val ws = workspaceRepository.findAll().single { it.name == wsName }

        // GET /profile рендерится
        mockMvc.perform(get("/profile").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("user/profile"))

        // Подключаем VK
        mockMvc.perform(
            post("/profile/vk").session(session).with(csrf())
                .param("vkUserId", "987654321")
                .param("vkMessagesAllowed", "true")
        ).andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/profile"))

        val member = workspaceMemberRepository.findByWorkspaceIdAndUserId(ws.id!!, user.id!!)
        assertThat(member).isNotNull()
        assertThat(member!!.vkUserId).isEqualTo(987654321L)
        assertThat(member.vkMessagesAllowed).isTrue()
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun createUser(email: String, consent: Boolean): User =
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = false
                consentGivenAt = if (consent) Instant.now() else null
            }
        )

    private fun createWorkspaceRaw(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда ${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    private fun createMemberRaw(workspaceId: Long, email: String, token: String): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                displayName = "Коллега"
                role = WorkspaceMemberRole.MEMBER
                birthDate = BIRTH_DATE
                this.email = email
                inviteToken = token
                inviteSentAt = Instant.now()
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

    companion object {
        const val PASSWORD = "password123"
        val BIRTH_DATE: LocalDate = LocalDate.of(1990, 5, 15)

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
