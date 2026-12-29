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
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.jdbc.core.JdbcTemplate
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
import javax.sql.DataSource

/**
 * Интеграционные тесты страницы настроек команды `/workspaces/{id}/settings`:
 * сохранение всех полей (название, TZ, окна дней,
 * сумма, treasurer по умолчанию, реквизиты СБП), валидация (невалидный ZoneId, days 0/366,
 * окно сбора > окна вишлиста, amount ≤ 0, невалидный телефон СБП), изоляция
 * (MEMBER / чужой workspace → 403), шифрование реквизитов at-rest (raw JDBC — plaintext
 * отсутствует), нормализация телефона (8-префикс/скобки/дефисы → +7XXXXXXXXXX) и
 * ротация invite-кода (старый код перестаёт находится).
 *
 * Паттерн — как WorkspaceFlowTest: реальный PostgreSQL (Testcontainers), MockMvc, логин
 * через POST /login → серверная сессия. Ключ шифрования реквизитов задан в тестовом
 * application.yml — шифрование ВКЛЮЧЕНО во всех тест-контекстах.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class WorkspaceSettingsTest {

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
    private lateinit var dataSource: DataSource

    private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun cleanDb() {
        jdbc = JdbcTemplate(dataSource)
        // Порядок важен из-за FK: workspace_members → workspaces → users
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // GET: рендер и предзаполнение
    // ------------------------------------------------------------------

    @Test
    fun `settings GET — ADMIN видит страницу, форма предзаполнена, invite-код и кандидаты treasurer'а на месте`() {
        val s = setup()

        mockMvc.perform(get(settingsPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andExpect(view().name("user/workspaces/settings"))
            .andExpect(model().attributeExists("form", "inviteCode", "members", "workspaceId"))
            .andExpect(model().attribute("inviteCode", s.ws.inviteCode))
            .andExpect(content().string(containsString(s.ws.name)))
            .andExpect(content().string(containsString(s.ws.inviteCode)))
            .andExpect(content().string(containsString("Копировать")))
    }

    @Test
    fun `settings GET — legacy plaintext телефон отображается нормализованным (сеттер формы)`() {
        val s = setup()
        // Legacy-строка до шифрования: plaintext в БД (сырой JDBC, минует JPA-конвертер)
        jdbc.update(
            "UPDATE workspaces SET payment_account = ? WHERE id = ?",
            "89991234567",
            s.ws.id,
        )

        mockMvc.perform(get(settingsPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            // Сеттер формы нормализовал legacy-значение при предзаполнении: +79991234567
            .andExpect(content().string(containsString("+79991234567")))
    }

    // ------------------------------------------------------------------
    // POST: сохранение всех полей + нормализация телефона
    // ------------------------------------------------------------------

    @Test
    fun `settings POST — сохраняются все поля, телефон нормализуется (8-префикс, скобки, дефисы)`() {
        val s = setup()
        val treasurer = newMember(s.ws.id!!, "Казначей по умолчанию", LocalDate.of(1988, 3, 3))

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", "Новое название команды")
                .param("timezone", "Asia/Novosibirsk")
                .param("askWishDaysBefore", "30")
                .param("startFundraisingDaysBefore", "10")
                .param("defaultAmount", "700")
                .param("defaultTreasurerMemberId", treasurer.id.toString())
                .param("paymentAccount", "8 (999) 123-45-67")
                .param("paymentBank", "Т-Банк")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(settingsPath(s)))

        val ws = workspaceRepository.findById(s.ws.id!!).orElseThrow()
        assertThat(ws.name).isEqualTo("Новое название команды")
        assertThat(ws.timezone).isEqualTo("Asia/Novosibirsk")
        assertThat(ws.askWishDaysBefore).isEqualTo(30)
        assertThat(ws.startFundraisingDaysBefore).isEqualTo(10)
        assertThat(ws.defaultAmount).isEqualTo(700)
        assertThat(ws.defaultTreasurerMemberId).isEqualTo(treasurer.id)
        assertThat(ws.paymentAccount).isEqualTo("+79991234567")
        assertThat(ws.paymentBankName).isEqualTo("Т-Банк")
        assertThat(ws.paymentMethodType).isEqualTo(PaymentMethodType.PHONE_SBP)
    }

    @Test
    fun `settings POST — реквизиты СБП шифруются at-rest (в БД нет plaintext)`() {
        val s = setup()
        // Каноничный вид: +7 + 10 цифр (уникальный, чтобы plaintext-проверка была осмысленной)
        val phone = "+79" + UUID.randomUUID().toString().filter { it.isDigit() }.take(9)

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "21")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "500")
                .param("paymentAccount", phone)
                .param("paymentBank", "Сбербанк")
        )
            .andExpect(status().is3xxRedirection())

        // JPA-чтение — расшифрованный plaintext (конвертер transparent'ен для домена)
        val loaded = workspaceRepository.findById(s.ws.id!!).orElseThrow()
        assertThat(loaded.paymentAccount).isEqualTo(phone)
        assertThat(loaded.paymentBankName).isEqualTo("Сбербанк")

        // Сырой JDBC (минует конвертеры) — шифртекст, plaintext отсутствует
        val raw = jdbc.queryForMap(
            "SELECT payment_account, payment_bank_name FROM workspaces WHERE id = ?",
            s.ws.id,
        )
        assertThat(raw["payment_account"] as String).startsWith("ENC:v1:")
        assertThat(raw["payment_account"] as String).doesNotContain(phone)
        assertThat(raw["payment_bank_name"] as String).startsWith("ENC:v1:")
        assertThat(raw["payment_bank_name"] as String).doesNotContain("Сбербанк")
    }

    // ------------------------------------------------------------------
    // Валидация
    // ------------------------------------------------------------------

    @Test
    fun `settings POST — невалидный ZoneId → ошибка поля timezone`() {
        val s = setup()

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Mars")
                .param("askWishDaysBefore", "21")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "500")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/workspaces/settings"))
            .andExpect(model().attributeHasFieldErrors("form", "timezone"))

        assertThat(workspaceRepository.findById(s.ws.id!!).orElseThrow().timezone).isEqualTo("Europe/Moscow")
    }

    @Test
    fun `settings POST — days 0 и 366 → ошибка полей, days 1 и 365 — валидна граница`() {
        val s = setup()

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "0")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "500")
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("form", "askWishDaysBefore"))

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "366")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "500")
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("form", "askWishDaysBefore"))

        // Граница 1..365 валидна
        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "365")
                .param("startFundraisingDaysBefore", "1")
                .param("defaultAmount", "500")
        )
            .andExpect(status().is3xxRedirection())
    }

    @Test
    fun `settings POST — окно сбора больше окна вишлиста → ошибка поля startFundraisingDaysBefore`() {
        val s = setup()

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "7")
                .param("startFundraisingDaysBefore", "21")
                .param("defaultAmount", "500")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/workspaces/settings"))
            .andExpect(model().attributeHasFieldErrors("form", "startFundraisingDaysBefore"))
            .andExpect(content().string(containsString("Окно сбора не может быть больше окна вишлиста")))

        assertThat(workspaceRepository.findById(s.ws.id!!).orElseThrow().startFundraisingDaysBefore)
            .isEqualTo(7) // дефолт не изменён
    }

    @Test
    fun `settings POST — окна вишлиста и сбора равны → сохранение проходит (граница равенства)`() {
        val s = setup()

        // Равенство допустимо: отклоняется только startFundraisingDaysBefore > askWishDaysBefore
        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "21")
                .param("startFundraisingDaysBefore", "21")
                .param("defaultAmount", "500")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(settingsPath(s)))

        val ws = workspaceRepository.findById(s.ws.id!!).orElseThrow()
        assertThat(ws.askWishDaysBefore).isEqualTo(21)
        assertThat(ws.startFundraisingDaysBefore).isEqualTo(21)
    }

    @Test
    fun `settings POST — amount ≤ 0 → ошибка поля defaultAmount`() {
        val s = setup()

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "21")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "0")
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("form", "defaultAmount"))

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "21")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "-100")
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("form", "defaultAmount"))
    }

    @Test
    fun `settings POST — невалидный телефон СБП → ошибка поля paymentAccount (мусор и короткий номер)`() {
        val s = setup()

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "21")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "500")
                .param("paymentAccount", "abc")
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("form", "paymentAccount"))

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "21")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "500")
                .param("paymentAccount", "12345")
        )
            .andExpect(status().isOk())
            .andExpect(model().attributeHasFieldErrors("form", "paymentAccount"))

        assertThat(workspaceRepository.findById(s.ws.id!!).orElseThrow().paymentAccount).isNull()
    }

    @Test
    fun `settings POST — treasurer из чужого workspace → 403, настройки не сохранены`() {
        val s = setup()
        val otherWs = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Чужая команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )
        val otherMember = newMember(otherWs.id!!, "Чужой коллега", LocalDate.of(1990, 9, 9))

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("name", s.ws.name)
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "21")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "500")
                .param("defaultTreasurerMemberId", otherMember.id.toString())
        )
            .andExpect(status().isForbidden())

        assertThat(workspaceRepository.findById(s.ws.id!!).orElseThrow().defaultTreasurerMemberId).isNull()
    }

    // ------------------------------------------------------------------
    // Изоляция: MEMBER и чужой workspace → 403
    // ------------------------------------------------------------------

    @Test
    fun `settings — MEMBER получает 403 на GET и POST`() {
        val s = setup()
        val memberUser = createUser()
        newMember(s.ws.id!!, "Рядовой коллега", LocalDate.of(1990, 5, 5), userId = memberUser.id)
        val memberSession = login(memberUser.email)

        mockMvc.perform(get(settingsPath(s)).session(memberSession))
            .andExpect(status().isForbidden())

        mockMvc.perform(
            post(settingsPath(s)).session(memberSession).with(csrf())
                .param("name", "Перехваченное имя")
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "21")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "500")
        )
            .andExpect(status().isForbidden())

        assertThat(workspaceRepository.findById(s.ws.id!!).orElseThrow().name).isEqualTo(s.ws.name)
    }

    @Test
    fun `settings — чужой workspace (не member) получает 403 на GET и POST`() {
        val s = setup()
        val outsider = createUser()
        val outsiderSession = login(outsider.email)

        mockMvc.perform(get(settingsPath(s)).session(outsiderSession))
            .andExpect(status().isForbidden())

        mockMvc.perform(
            post(settingsPath(s)).session(outsiderSession).with(csrf())
                .param("name", "Перехваченное имя")
                .param("timezone", "Europe/Moscow")
                .param("askWishDaysBefore", "21")
                .param("startFundraisingDaysBefore", "7")
                .param("defaultAmount", "500")
        )
            .andExpect(status().isForbidden())
    }

    // ------------------------------------------------------------------
    // Ротация invite-кода
    // ------------------------------------------------------------------

    @Test
    fun `settings invite-code rotate — ADMIN выпускает новый код, старый перестаёт находится`() {
        val s = setup()
        val oldCode = s.ws.inviteCode
        assertThat(workspaceRepository.findByInviteCode(oldCode)).isNotNull()

        mockMvc.perform(post("${settingsPath(s)}/invite-code/rotate").session(s.adminSession).with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(settingsPath(s)))

        val newCode = workspaceRepository.findById(s.ws.id!!).orElseThrow().inviteCode
        assertThat(newCode).isNotEqualTo(oldCode)
        assertThat(workspaceRepository.findByInviteCode(oldCode)).isNull()
        assertThat(workspaceRepository.findByInviteCode(newCode)).isNotNull()
        // Новый код — криптостойкий (≥128 бит → 22 символа Base64-url без padding)
        assertThat(newCode).hasSizeGreaterThanOrEqualTo(22)
    }

    @Test
    fun `settings invite-code rotate — MEMBER получает 403, код не изменён`() {
        val s = setup()
        val memberUser = createUser()
        newMember(s.ws.id!!, "Рядовой коллега", LocalDate.of(1990, 5, 5), userId = memberUser.id)
        val memberSession = login(memberUser.email)

        mockMvc.perform(post("${settingsPath(s)}/invite-code/rotate").session(memberSession).with(csrf()))
            .andExpect(status().isForbidden())

        assertThat(workspaceRepository.findById(s.ws.id!!).orElseThrow().inviteCode).isEqualTo(s.ws.inviteCode)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private class Setup(
        val ws: Workspace,
        val adminMember: WorkspaceMember,
        val adminSession: MockHttpSession,
    )

    private fun setup(): Setup {
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                timezone = "Europe/Moscow"
            }
        )
        val adminUser = createUser()
        val adminMember = newMember(
            ws.id!!, "Админ команды", LocalDate.of(1990, 1, 10),
            userId = adminUser.id, role = WorkspaceMemberRole.ADMIN,
        )
        return Setup(ws, adminMember, login(adminUser.email))
    }

    private fun settingsPath(s: Setup) = "/workspaces/${s.ws.id}/settings"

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

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
