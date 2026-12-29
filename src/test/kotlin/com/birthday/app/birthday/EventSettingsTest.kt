package com.birthday.app.birthday

import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.BirthdayMemberTreasurerException
import com.birthday.app.birthday.service.EventService
import com.birthday.app.payment.service.PaymentDetailsResolver
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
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
 * Интеграционные тесты UI настроек события и списка/деталей (PLAN.md §5 M5, §3 п.3):
 * сохранение treasurer'а + кастомных реквизитов (`custom_payment_details`, jsonb) — только ADMIN;
 * treasurer не из workspace / MEMBER → 403; невалидный paymentMethod → ошибка формы; пустые
 * реквизиты → override снимается (null); warning-бейдж «нет treasurer'а» админу в списке;
 * переназначение treasurer'а после FUNDRAISING допустимо; **anti-spoiler (b)** на детальной
 * странице: именинник не видит детали своего активного события (403), COMPLETED — видно.
 *
 * Ревью M5 (MINOR): назначение **именинника treasurer'ом** → ошибка поля формы
 * (MINOR-1); **длина реквизитов** > 200 символов → ошибка полей формы (MINOR-8, @Size).
 *
 * Паттерн — как BirthdayEventFlowTest: реальный PostgreSQL, MockMvc, логин через POST /login.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class EventSettingsTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var birthdayEventRepository: BirthdayEventRepository

    @Autowired
    private lateinit var eventService: EventService

    @Autowired
    private lateinit var paymentDetailsResolver: PaymentDetailsResolver

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Сохранение настроек (treasurer + custom_payment_details)
    // ------------------------------------------------------------------

    @Test
    fun `settings — ADMIN назначает treasurer и кастомные реквизиты (jsonb round-trip, телефон нормализуется)`() {
        val s = setup()
        val newTreasurer = newMember(s.ws.id!!, "Новый казначей", LocalDate.of(1990, 8, 8))

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("treasurerMemberId", newTreasurer.id.toString())
                .param("paymentMethod", "PHONE_SBP")
                .param("paymentAccount", "8 (999) 123-45-67")
                .param("paymentBank", "Личный банк")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(eventPath(s)))

        val event = reload(s.event.id!!)
        assertThat(event.treasurerMemberId).isEqualTo(newTreasurer.id)
        // Телефон нормализован до валидации/сохранения: 8 (999) 123-45-67 → +79991234567
        assertThat(event.customPaymentDetails).isEqualTo(
            mapOf("method" to "PHONE_SBP", "account" to "+79991234567", "bank" to "Личный банк"),
        )
    }

    @Test
    fun `settings — CARD (legacy) в форме → ошибка валидации, реквизиты не сохранены (только СБП)`() {
        val s = setup()

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("paymentMethod", "CARD")
                .param("paymentAccount", "+79991234567")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/events/detail"))
            .andExpect(model().attributeHasFieldErrors("form", "paymentMethod"))
            .andExpect(content().string(containsString("Некорректный способ оплаты")))

        assertThat(reload(s.event.id!!).customPaymentDetails).isNull()
    }

    @Test
    fun `settings — legacy CARD в БД читается и отображается как есть (read-only, без выбора CARD в UI)`() {
        val s = setup()
        val event = reload(s.event.id!!)
        event.customPaymentDetails = mapOf("method" to "CARD", "account" to "5555 44**", "bank" to "Личный банк")
        birthdayEventRepository.saveAndFlush(event)

        // Резолвер legacy-CARD отображает как есть (способ + реквизиты без изменений)
        val details = paymentDetailsResolver.resolve(
            reload(s.event.id!!),
            workspaceRepository.findById(s.ws.id!!).orElseThrow(),
        )
        assertThat(details.method).isEqualTo(PaymentMethodType.CARD)
        assertThat(details.account).isEqualTo("5555 44**")

        // Детальная страница: legacy-значение в форме (prefill) + инфо-блок, опции CARD в select нет
        mockMvc.perform(get(eventPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andExpect(view().name("user/events/detail"))
            // Legacy-значение prefill-ится в форму (телефон не нормализуется — маска карты)
            .andExpect(content().string(containsString("5555 44**")))
            .andExpect(content().string(containsString("устаревший способ оплаты «Карта»")))
            .andExpect(content().string(not(containsString("<option value=\"CARD\">"))))
    }

    @Test
    fun `settings — legacy-CARD override события — очистка полей снимает override, treasurer сохраняется`() {
        val s = setup()
        val event = reload(s.event.id!!)
        event.customPaymentDetails = mapOf("method" to "CARD", "account" to "5555 44**", "bank" to "Личный банк")
        birthdayEventRepository.saveAndFlush(event)
        val treasurer = newMember(s.ws.id!!, "Казначей", LocalDate.of(1991, 2, 2))

        // Пустые реквизиты (legacy-маска карты очищена) + treasurer → сохранение проходит;
        // override сбрасывается (customPaymentDetails = null → method/account/bank — fallback на workspace)
        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("treasurerMemberId", treasurer.id.toString())
                .param("paymentMethod", "")
                .param("paymentAccount", "")
                .param("paymentBank", "")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(eventPath(s)))

        val reloaded = reload(s.event.id!!)
        assertThat(reloaded.treasurerMemberId).isEqualTo(treasurer.id)
        assertThat(reloaded.customPaymentDetails).isNull()
    }

    @Test
    fun `settings — телефон СБП — мусор → ошибка поля, валидный телефон проходит`() {
        val s = setup()

        // Мусор → ошибка поля paymentAccount, реквизиты не сохранены
        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("paymentMethod", "PHONE_SBP")
                .param("paymentAccount", "abc")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/events/detail"))
            .andExpect(model().attributeHasFieldErrors("form", "paymentAccount"))
            .andExpect(content().string(containsString("Телефон СБП в формате +7XXXXXXXXXX")))
        assertThat(reload(s.event.id!!).customPaymentDetails).isNull()

        // Валидный телефон (с маской) проходит и нормализуется
        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("paymentMethod", "PHONE_SBP")
                .param("paymentAccount", "+7 (912) 345-67-89")
        )
            .andExpect(status().is3xxRedirection())
        assertThat(reload(s.event.id!!).customPaymentDetails)
            .isEqualTo(mapOf("method" to "PHONE_SBP", "account" to "+79123456789"))
    }

    @Test
    fun `settings — пустые реквизиты снимают override (custom_payment_details = null)`() {
        val s = setup()
        // Сначала сохраняем override
        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("paymentMethod", "PHONE_SBP")
                .param("paymentAccount", "+79991234567")
        )
            .andExpect(status().is3xxRedirection())
        assertThat(reload(s.event.id!!).customPaymentDetails).isNotNull()

        // Затем пустые реквизиты → override снимается
        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("paymentMethod", "")
                .param("paymentAccount", "")
                .param("paymentBank", "")
        )
            .andExpect(status().is3xxRedirection())
        assertThat(reload(s.event.id!!).customPaymentDetails).isNull()
    }

    @Test
    fun `settings — невалидный paymentMethod → ошибка формы, реквизиты не сохранены`() {
        val s = setup()

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("paymentMethod", "CRYPTO")
                .param("paymentAccount", "xxx")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/events/detail"))
            .andExpect(model().attributeHasFieldErrors("form", "paymentMethod"))
            .andExpect(content().string(containsString("Некорректный способ оплаты")))

        assertThat(reload(s.event.id!!).customPaymentDetails).isNull()
    }

    @Test
    fun `settings — MEMBER → 403, treasurer чужого workspace → 403 (изоляция)`() {
        val s = setup()
        val memberUser = createUser()
        val memberSession = login(memberUser.email)

        // MEMBER не может сохранять настройки
        mockMvc.perform(
            post(settingsPath(s)).session(memberSession).with(csrf())
                .param("treasurerMemberId", s.adminMember.id.toString())
        )
            .andExpect(status().isForbidden())

        // treasurer из ДРУГОГО workspace → 403 (requireMemberInWorkspace)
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
                .param("treasurerMemberId", otherMember.id.toString())
        )
            .andExpect(status().isForbidden())
        assertThat(reload(s.event.id!!).treasurerMemberId).isNull()
    }

    @Test
    fun `settings — переназначение treasurer'а после FUNDRAISING допустимо (§5 M5)`() {
        val s = setup()
        val treasurer1 = newMember(s.ws.id!!, "Казначей один", LocalDate.of(1990, 10, 10))
        val treasurer2 = newMember(s.ws.id!!, "Казначей два", LocalDate.of(1990, 11, 11))
        // Событие в FUNDRAISING с treasurer1
        val managed = reload(s.event.id!!)
        managed.treasurerMemberId = treasurer1.id
        managed.status = BirthdayEventStatus.FUNDRAISING
        birthdayEventRepository.saveAndFlush(managed)

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("treasurerMemberId", treasurer2.id.toString())
        )
            .andExpect(status().is3xxRedirection())
        assertThat(reload(s.event.id!!).treasurerMemberId).isEqualTo(treasurer2.id)
    }

    @Test
    fun `settings — назначение именинника treasurer'ом → ошибка поля формы, treasurer не сохранён (MINOR-1)`() {
        val s = setup() // bday — именинник события; treasurer не назначен

        // UI: ошибка валидации поля treasurerMemberId, деталь перерисована
        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("treasurerMemberId", s.bday.id.toString())
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/events/detail"))
            .andExpect(model().attributeHasFieldErrors("form", "treasurerMemberId"))
            .andExpect(content().string(containsString("Именинник не может быть ответственным за сбор своего события")))
        assertThat(reload(s.event.id!!).treasurerMemberId).isNull()

        // Сервисный уровень (прямой вызов мимо формы) — BirthdayMemberTreasurerException
        assertThatExceptionOfType(BirthdayMemberTreasurerException::class.java)
            .isThrownBy {
                eventService.updateEventSettings(s.ws.id!!, s.event.id!!, s.adminMember.userId!!, s.bday.id, null)
            }
        assertThat(reload(s.event.id!!).treasurerMemberId).isNull()
    }

    @Test
    fun `settings — реквизиты длиннее 200 символов → ошибка полей формы, реквизиты не сохранены (MINOR-8)`() {
        val s = setup()
        val tooLong = "x".repeat(201)

        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("paymentMethod", "PHONE_SBP")
                .param("paymentAccount", tooLong)
                .param("paymentBank", tooLong)
        )
            .andExpect(status().isOk())
            .andExpect(view().name("user/events/detail"))
            .andExpect(model().attributeHasFieldErrors("form", "paymentAccount"))
            .andExpect(model().attributeHasFieldErrors("form", "paymentBank"))
            .andExpect(content().string(containsString("не длиннее 200 символов")))
        assertThat(reload(s.event.id!!).customPaymentDetails).isNull()

        // Граница: банк ровно 200 символов + валидный телефон — валидно (сохраняется)
        mockMvc.perform(
            post(settingsPath(s)).session(s.adminSession).with(csrf())
                .param("paymentMethod", "PHONE_SBP")
                .param("paymentAccount", "+79991234567")
                .param("paymentBank", "x".repeat(200))
        )
            .andExpect(status().is3xxRedirection())
        assertThat(reload(s.event.id!!).customPaymentDetails).isNotNull()
    }

    // ------------------------------------------------------------------
    // Список: warning-бейдж «нет treasurer'а» (§5 M5, §3 п.3)
    // ------------------------------------------------------------------

    @Test
    fun `список — warning-бейдж «нет treasurer'а» виден ADMIN'у, скрыт от MEMBER, COMPLETED — без бейджа`() {
        val s = setup() // workspace БЕЗ дефолтного treasurer'а → treasurer события null
        val event = reload(s.event.id!!)

        // ADMIN видит бейдж на активном событии без treasurer'а
        mockMvc.perform(get(eventsPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Нет treasurer'а")))

        // MEMBER бейдж НЕ видит (у пользователя ДОЛЖНА быть member-запись — иначе 403 на списке)
        val memberUser = createUser()
        newMember(s.ws.id!!, "Рядовой коллега", LocalDate.of(1990, 5, 5), userId = memberUser.id)
        mockMvc.perform(get(eventsPath(s)).session(login(memberUser.email)))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString("Нет treasurer'а"))))

        // COMPLETED-событие без treasurer'а — бейдж не рендерится (сбор уже не запустится)
        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.status = BirthdayEventStatus.COMPLETED
        birthdayEventRepository.saveAndFlush(managed)
        mockMvc.perform(get(eventsPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString("Нет treasurer'а"))))
    }

    // ------------------------------------------------------------------
    // Детальная страница: рендер + warning + anti-spoiler (b)
    // ------------------------------------------------------------------

    @Test
    fun `детальная страница — админ видит предупреждение «назначьте ответственного» без treasurer'а`() {
        val s = setup() // treasurer не назначен

        mockMvc.perform(get(eventPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andExpect(view().name("user/events/detail"))
            .andExpect(content().string(containsString("Назначьте ответственного за сбор")))
            .andExpect(content().string(containsString(s.bday.displayName)))
    }

    @Test
    fun `детальная страница — anti-spoiler (b) — именинник не видит детали своего активного события (403), COMPLETED видно`() {
        val s = setup()
        // Именинник с учёткой
        val bdayUser = createUser()
        val bdayMemberWithUser = newMember(
            s.ws.id!!, "Залогиненный именинник", LocalDate.of(1990, 12, 12), userId = bdayUser.id,
        )
        val event = eventService.createEventInternal(s.ws.id!!, bdayMemberWithUser.id!!, 2026)
        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.status = BirthdayEventStatus.FUNDRAISING
        birthdayEventRepository.saveAndFlush(managed)
        val bdaySession = login(bdayUser.email)

        // Активное событие (FUNDRAISING) — 403 (anti-spoiler путь (b), §7)
        mockMvc.perform(get("/workspaces/${s.ws.id}/events/${event.id}").session(bdaySession))
            .andExpect(status().isForbidden())

        // COMPLETED — видно (событие больше не «активно» — решение M3)
        val completed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        completed.status = BirthdayEventStatus.COMPLETED
        birthdayEventRepository.saveAndFlush(completed)
        mockMvc.perform(get("/workspaces/${s.ws.id}/events/${event.id}").session(bdaySession))
            .andExpect(status().isOk())
    }

    @Test
    fun `детальная страница — чужой workspace → 403`() {
        val s = setup()
        val outsiderUser = createUser()
        mockMvc.perform(get(eventPath(s)).session(login(outsiderUser.email)))
            .andExpect(status().isForbidden())
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private class Setup(
        val ws: Workspace,
        val event: com.birthday.app.birthday.model.BirthdayEvent,
        val adminMember: WorkspaceMember,
        val bday: WorkspaceMember,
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
        val adminMember = newMember(ws.id!!, "Админ команды", LocalDate.of(1990, 1, 10), userId = adminUser.id, role = WorkspaceMemberRole.ADMIN)
        val bday = newMember(ws.id!!, "Именинник события", LocalDate.of(1990, 6, 20))
        val event = eventService.createEventInternal(ws.id!!, bday.id!!, 2026)
        return Setup(ws, event, adminMember, bday, login(adminUser.email))
    }

    private fun eventsPath(s: Setup) = "/workspaces/${s.ws.id}/events"

    private fun eventPath(s: Setup) = "/workspaces/${s.ws.id}/events/${s.event.id}"

    private fun settingsPath(s: Setup) = "/workspaces/${s.ws.id}/events/${s.event.id}/settings"

    private fun reload(eventId: Long) = birthdayEventRepository.findById(eventId).orElseThrow()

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