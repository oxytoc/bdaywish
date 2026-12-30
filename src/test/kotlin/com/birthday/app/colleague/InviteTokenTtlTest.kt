package com.birthday.app.colleague

import com.birthday.app.colleague.controller.InviteController
import com.birthday.app.colleague.dto.ClaimForm
import com.birthday.app.colleague.dto.MemberCreateForm
import com.birthday.app.colleague.service.InviteExpiredException
import com.birthday.app.colleague.service.InvalidInviteException
import com.birthday.app.colleague.service.MemberClaimService
import com.birthday.app.colleague.service.MemberService
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Интеграционные тесты TTL инвайт-токена (миграция V9):
 * - генерация токена (создание member'а / CSV-импорт / resend) ставит `invite_token_expires_at`
 * ≈ now + 7 дней ([MemberService.INVITE_TOKEN_TTL_DAYS]);
 * - resend обновляет токен И TTL;
 * - после успешного claim `invite_token_expires_at` обнуляется (токен израсходован);
 * - claim по истёкшему токену отклоняется ([InviteExpiredException] — подкласс
 * [InvalidInviteException], общие catch-блоки не ломаются);
 * - UI: GET/POST `/invite/{token}` с истёкшим токеном → понятное сообщение
 * [InviteController.EXPIRED_INVITE_MESSAGE] (не общее «не найден или устарел»);
 * - legacy-строка без expiry (null) claim НЕ блокирует (backfill V9 + defensive).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.invite-per-minute=1000",
    ],
)
class InviteTokenTtlTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var memberService: MemberService
    @Autowired private lateinit var memberClaimService: MemberClaimService
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Генерация токена → TTL
    // ------------------------------------------------------------------

    @Test
    fun `создание member'а — invite_token_expires_at ≈ now + 7 дней`() {
        val (ws, admin) = createWorkspaceWithAdmin()
        val member = memberService.createMember(
            ws.id!!,
            admin.id!!,
            MemberCreateForm(
                displayName = "Коллега",
                birthDate = BIRTH_DATE,
                email = "colleague-${UUID.randomUUID().toString().take(6)}@example.com",
                attested = true,
            ),
        )

        assertThat(member.inviteToken).isNotBlank()
        val expiresAt = member.inviteTokenExpiresAt
        assertThat(expiresAt).isNotNull()
        // now + 7 дней (допуск ±1 минута — Instant.now() внутри сервиса)
        val expectedMin = Instant.now().plus(MemberService.INVITE_TOKEN_TTL_DAYS - 1, ChronoUnit.DAYS).minusSeconds(60)
        val expectedMax = Instant.now().plus(MemberService.INVITE_TOKEN_TTL_DAYS + 1, ChronoUnit.DAYS).plusSeconds(60)
        assertThat(expiresAt).isBetween(expectedMin, expectedMax)
    }

    @Test
    fun `resendInvite — новый токен и СВЕЖИЙ TTL (старый expiry заменён)`() {
        val (ws, admin) = createWorkspaceWithAdmin()
        val member = memberService.createMember(
            ws.id!!,
            admin.id!!,
            MemberCreateForm(
                displayName = "Коллега",
                birthDate = BIRTH_DATE,
                email = "colleague-${UUID.randomUUID().toString().take(6)}@example.com",
                attested = true,
            ),
        )
        val oldToken = member.inviteToken
        val oldExpiry = member.inviteTokenExpiresAt

        // Старим токен вручную (эмуляция «прошло 7 дней») — resend должен обновить ОБА поля.
        val stale = workspaceMemberRepository.findById(member.id!!).orElseThrow()
        stale.inviteTokenExpiresAt = Instant.now().minus(1, ChronoUnit.DAYS)
        workspaceMemberRepository.saveAndFlush(stale)

        val resent = memberService.resendInvite(ws.id!!, member.id!!, admin.id!!)

        assertThat(resent.inviteToken).isNotBlank().isNotEqualTo(oldToken)
        val newExpiry = resent.inviteTokenExpiresAt
        assertThat(newExpiry).isNotNull().isAfter(Instant.now()) // свежий TTL
        assertThat(newExpiry).isAfter(oldExpiry!!) // заменён, а не накоплен
        // Resend «оживил» токен: claim по НОВОМУ токену проходит TTL-гейт
        val claimed = memberClaimService.claim(
            resent.inviteToken!!,
            ClaimForm(password = PASSWORD, passwordConfirm = PASSWORD, consent = true),
        )
        assertThat(claimed.userId).isNotNull()
    }

    @Test
    fun `CSV-импорт — у импортированных member'ов выставлен TTL`() {
        val (ws, admin) = createWorkspaceWithAdmin()
        val csv = """
            display_name,birth_date,email
            Импорт Коллега,1990-05-15,imported-${UUID.randomUUID().toString().take(6)}@example.com
        """.trimIndent()

        memberService.importCsv(ws.id!!, admin.id!!, csv)

        val imported = workspaceMemberRepository.findByWorkspaceId(ws.id!!)
            .single { it.email?.startsWith("imported-") == true }
        assertThat(imported.inviteToken).isNotBlank()
        assertThat(imported.inviteTokenExpiresAt).isNotNull()
        assertThat(imported.inviteTokenExpiresAt!!).isAfter(Instant.now())
    }

    // ------------------------------------------------------------------
    // Claim по истёкшему токену
    // ------------------------------------------------------------------

    @Test
    fun `claim по истёкшему токену — InviteExpiredException (подкласс InvalidInviteException)`() {
        val ws = createWorkspaceRaw()
        val token = "expired-${UUID.randomUUID()}"
        val member = createMemberRaw(ws.id!!, "expired-${UUID.randomUUID().toString().take(6)}@example.com", token)
        member.inviteTokenExpiresAt = Instant.now().minus(1, ChronoUnit.DAYS)
        workspaceMemberRepository.saveAndFlush(member)

        assertThatThrownBy {
            memberClaimService.claim(token, ClaimForm(password = PASSWORD, passwordConfirm = PASSWORD, consent = true))
        }.isInstanceOf(InviteExpiredException::class.java)
            .isInstanceOf(InvalidInviteException::class.java) // подкласс — общие catch-блоки работают

        // Токен НЕ погашен и member не активирован (отказ — без мутаций)
        val untouched = workspaceMemberRepository.findByInviteToken(token)
        assertThat(untouched).isNotNull()
        assertThat(untouched!!.userId).isNull()
    }

    @Test
    fun `claim по неистёкшему токену — успех (TTL-гейт не мешает)`() {
        val ws = createWorkspaceRaw()
        val token = "fresh-${UUID.randomUUID()}"
        val member = createMemberRaw(ws.id!!, "fresh-${UUID.randomUUID().toString().take(6)}@example.com", token)
        member.inviteTokenExpiresAt = Instant.now().plus(MemberService.INVITE_TOKEN_TTL_DAYS, ChronoUnit.DAYS)
        workspaceMemberRepository.saveAndFlush(member)

        val claimed = memberClaimService.claim(
            token,
            ClaimForm(password = PASSWORD, passwordConfirm = PASSWORD, consent = true),
        )
        assertThat(claimed.userId).isNotNull()
        assertThat(claimed.inviteToken).isNull() // погашен (одноразовость)
        assertThat(claimed.inviteTokenExpiresAt).isNull() // токен израсходован — TTL обнулён
        // Персистентность: после коммита claim'а expiry обнулён и в БД
        val persisted = workspaceMemberRepository.findById(claimed.id!!).orElseThrow()
        assertThat(persisted.inviteTokenExpiresAt).isNull()
    }

    @Test
    fun `claim по legacy-строке без expiry (null) — не блокируется (defensive, backfill V9)`() {
        val ws = createWorkspaceRaw()
        val token = "legacy-${UUID.randomUUID()}"
        val member = createMemberRaw(ws.id!!, "legacy-${UUID.randomUUID().toString().take(6)}@example.com", token)
        member.inviteTokenExpiresAt = null // строка до V9 / defensive
        workspaceMemberRepository.saveAndFlush(member)

        val claimed = memberClaimService.claim(
            token,
            ClaimForm(password = PASSWORD, passwordConfirm = PASSWORD, consent = true),
        )
        assertThat(claimed.userId).isNotNull()
    }

    // ------------------------------------------------------------------
    // UI: понятное сообщение для истёкшего инвайта
    // ------------------------------------------------------------------

    @Test
    fun `GET invite с истёкшим токеном — понятное сообщение об истечении (не «не найден»)`() {
        val ws = createWorkspaceRaw()
        val token = "expired-ui-${UUID.randomUUID()}"
        val member = createMemberRaw(ws.id!!, "expired-ui-${UUID.randomUUID().toString().take(6)}@example.com", token)
        member.inviteTokenExpiresAt = Instant.now().minus(1, ChronoUnit.DAYS)
        workspaceMemberRepository.saveAndFlush(member)

        mockMvc.perform(get("/invite/$token"))
            .andExpect(status().isOk())
            .andExpect(model().attribute("error", InviteController.EXPIRED_INVITE_MESSAGE))
    }

    @Test
    fun `POST claim с истёкшим токеном — понятное сообщение (pre-check до claim)`() {
        val ws = createWorkspaceRaw()
        val token = "expired-post-${UUID.randomUUID()}"
        val member = createMemberRaw(ws.id!!, "expired-post-${UUID.randomUUID().toString().take(6)}@example.com", token)
        member.inviteTokenExpiresAt = Instant.now().minus(1, ChronoUnit.DAYS)
        workspaceMemberRepository.saveAndFlush(member)

        mockMvc.perform(
            post("/invite/$token").with(csrf())
                .param("password", PASSWORD)
                .param("passwordConfirm", PASSWORD)
                .param("consent", "true"),
        )
            .andExpect(status().isOk())
            .andExpect(model().attribute("error", InviteController.EXPIRED_INVITE_MESSAGE))

        // Member не активирован (отказ до мутаций)
        assertThat(workspaceMemberRepository.findByInviteToken(token)!!.userId).isNull()
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн MemberClaimTest)
    // ------------------------------------------------------------------

    private fun createWorkspaceWithAdmin(): Pair<Workspace, User> {
        val admin = createUser("admin-${UUID.randomUUID().toString().take(8)}@example.com")
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда ${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                userId = admin.id
                displayName = "Админ"
                role = WorkspaceMemberRole.ADMIN
                birthDate = BIRTH_DATE
                email = admin.email
            }
        )
        return ws to admin
    }

    private fun createUser(email: String): User =
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = true
                consentGivenAt = Instant.now()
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

    companion object {
        const val PASSWORD = "password123"
        val BIRTH_DATE: LocalDate = LocalDate.of(1990, 5, 15)

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}