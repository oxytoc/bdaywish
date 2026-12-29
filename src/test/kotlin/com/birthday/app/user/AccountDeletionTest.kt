package com.birthday.app.user

import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.AuthToken
import com.birthday.app.user.model.AuthTokenType
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.AuthTokenRepository
import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.AuthTokenCodec
import com.birthday.app.user.service.UserService
import org.assertj.core.api.Assertions.assertThat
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Интеграционные тесты удаления аккаунта (PLAN.md §5 M6, §13.12 — кнопка «Удалить аккаунт»
 * в профиле):
 * - учётка удаляется; `auth_tokens` — каскадом (V4 ON DELETE CASCADE);
 * - записи-коллеги в командах ОСТАЮТСЯ (workspace_members.user_id → NULL, V3 SET NULL) —
 *   данные команды не сносит удаление аккаунта (§13.12: для этого — удаление workspace);
 * - живые сессии гасятся (включая текущую) — следующий запрос анонимный → /login;
 * - UI: POST `/profile/delete` → 302 `/login?account-deleted`, пользователь удалён.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class AccountDeletionTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var userService: UserService
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var authTokenRepository: AuthTokenRepository
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        authTokenRepository.deleteAll()
        userRepository.deleteAll()
    }

    @Test
    fun `deleteAccount — учётка и auth_tokens удалены, членства остаются с user_id NULL`() {
        val user = createUser("delete-me-${UUID.randomUUID().toString().take(8)}@example.com")
        createEmailVerifyToken(user.id!!)
        val ws = createWorkspaceRaw()
        val member = createMemberRaw(ws.id!!, user.id!!)

        userService.deleteAccount(user.id!!)

        // Учётка удалена; auth_tokens — каскадом (V4)
        assertThat(userRepository.findById(user.id!!)).isEmpty
        assertThat(authTokenRepository.findByUserIdAndType(user.id!!, AuthTokenType.EMAIL_VERIFY)).isEmpty()

        // Запись-коллега ОСТАЛАСЬ (данные команды), привязка к аккаунту снята (V3 SET NULL)
        val leftover = workspaceMemberRepository.findById(member.id!!).orElseThrow()
        assertThat(leftover.userId).isNull()
        assertThat(leftover.displayName).isEqualTo(member.displayName)

        // Workspace не тронут (удаление аккаунта ≠ удаление команды, §13.12)
        assertThat(workspaceRepository.findById(ws.id!!)).isPresent
    }

    @Test
    fun `POST profile-delete — 302 на login, пользователь удалён, сессия погашена`() {
        val email = "delete-ui-${UUID.randomUUID().toString().take(8)}@example.com"
        val user = createUser(email)
        createEmailVerifyToken(user.id!!)
        val ws = createWorkspaceRaw()
        createMemberRaw(ws.id!!, user.id!!)
        val session = login(email, PASSWORD)
        // Аутентифицированный запрос — сессия регистрируется трекинг-фильтром
        mockMvc.perform(get("/profile").session(session)).andExpect(status().isOk())

        mockMvc.perform(post("/profile/delete").session(session).with(csrf()).param("password", PASSWORD))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?account-deleted"))

        // Пользователь удалён (вместе с токенами — каскад)
        assertThat(userRepository.findByEmail(email)).isNull()
        assertThat(authTokenRepository.findByUserIdAndType(user.id!!, AuthTokenType.EMAIL_VERIFY)).isEmpty()
        // Сессия погашена (включая текущую) — следующий запрос требует логин
        assertThat(session.isInvalid).isTrue()
        mockMvc.perform(get("/profile").session(session))
            .andExpect(status().is3xxRedirection())
            .andExpect { result -> assertThat(result.response.redirectedUrl).endsWith("/login") }
    }

    @Test
    fun `удаление аккаунта не затрагивает ДРУГИХ пользователей и их сессии`() {
        val victim = createUser("victim-del-${UUID.randomUUID().toString().take(8)}@example.com")
        val bystander = createUser("bystander-del-${UUID.randomUUID().toString().take(8)}@example.com")
        val ws = createWorkspaceRaw()
        createMemberRaw(ws.id!!, victim.id!!)
        createMemberRaw(ws.id!!, bystander.id!!)
        val sessionVictim = login(victim.email, PASSWORD)
        val sessionBystander = login(bystander.email, PASSWORD)
        mockMvc.perform(get("/profile").session(sessionVictim)).andExpect(status().isOk())
        mockMvc.perform(get("/profile").session(sessionBystander)).andExpect(status().isOk())

        userService.deleteAccount(victim.id!!)

        assertThat(sessionVictim.isInvalid).isTrue()
        assertThat(sessionBystander.isInvalid).isFalse()
        mockMvc.perform(get("/profile").session(sessionBystander)).andExpect(status().isOk())
        assertThat(userRepository.findById(bystander.id!!)).isPresent
    }

    // ------------------------------------------------------------------
    // Helpers (паттерны WorkspaceFlowTest / PasswordResetTest)
    // ------------------------------------------------------------------

    private fun createUser(email: String): User =
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = false
                consentGivenAt = Instant.now()
            }
        )

    private fun createEmailVerifyToken(userId: Long) {
        val rawToken = AuthTokenCodec.newRawToken()
        authTokenRepository.saveAndFlush(
            AuthToken().apply {
                this.userId = userId
                type = AuthTokenType.EMAIL_VERIFY
                tokenHash = AuthTokenCodec.hash(rawToken)
                expiresAt = Instant.now().plus(UserService.VERIFY_TOKEN_TTL_HOURS, ChronoUnit.HOURS)
            }
        )
    }

    private fun createWorkspaceRaw(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда ${UUID.randomUUID().toString().take(8)}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    private fun createMemberRaw(workspaceId: Long, userId: Long): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.userId = userId
                displayName = "Коллега ${UUID.randomUUID().toString().take(6)}"
                role = WorkspaceMemberRole.MEMBER
                birthDate = LocalDate.of(1990, 5, 15)
                email = "member-${UUID.randomUUID().toString().take(6)}@example.com"
            }
        )

    private fun login(email: String, password: String): MockHttpSession {
        val result = mockMvc.perform(
            post("/login").with(csrf())
                .param("username", email)
                .param("password", password),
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