package com.birthday.app.birthday

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.BirthdayEventDuplicateException
import com.birthday.app.birthday.service.EventService
import com.birthday.app.birthday.service.InvalidEventTransitionException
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
import org.springframework.security.access.AccessDeniedException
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
import java.time.ZoneOffset
import java.util.UUID

/**
 * Интеграционные тесты событий дня рождения (PLAN.md §5 M3, §6 сценарий 2, §4.4, §7):
 * создание события командой (расчёт event_date — обычный/високосный год, **29 фев → 28 фев
 * в невисокосный** — конвенция M3), magic_token ≥128 бит + уникальный, TTL = event_date+3д,
 * уникат `(member, event_date)` → дубль-ошибка, права (не-ADMIN → 403, чужой member → 403),
 * ручной переход UPCOMING→WISH_REQUESTED (admin ok, повторный → ошибка),
 * **anti-spoiler путь (b)** (залогиненный именинник не видит своих АКТИВНЫХ событий;
 * COMPLETED видно — решение M3), изоляция workspace.
 *
 * Паттерн — как в WorkspaceFlowTest/MemberCrudTest: реальный PostgreSQL (Testcontainers),
 * MockMvc, логин через POST /login → серверная сессия; события создаются через [EventService]
 * или вручную через репозиторий. Rate-limit приподнят @TestPropertySource.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.register-per-minute=1000",
        "app.rate-limit.login-per-minute=1000",
        "app.rate-limit.wish-per-minute=1000",
    ],
)
class BirthdayEventFlowTest {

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
    private lateinit var workspaceService: WorkspaceService

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        // Порядок важен из-за FK: birthday_events → workspace_members → workspaces → users
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Создание события: event_date, magic_token, TTL, defaults
    // ------------------------------------------------------------------

    @Test
    fun `создание события - event_date из birth_date, magic_token 128 бит, TTL event_date+3д, статус UPCOMING`() {
        val admin = createUser("admin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val member = createMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))

        val event = eventService.createEvent(ws.id!!, member.id!!, 2026, admin.id!!)

        assertThat(event.id).isNotNull()
        assertThat(event.workspaceId).isEqualTo(ws.id)
        assertThat(event.birthdayMemberId).isEqualTo(member.id)
        // event_date = день/месяц birth_date в выбранном году
        assertThat(event.eventDate).isEqualTo(LocalDate.of(2026, 5, 15))
        // defaults/status
        assertThat(event.status).isEqualTo(BirthdayEventStatus.UPCOMING)
        assertThat(event.wishType).isNull()
        assertThat(event.wishText).isNull()
        assertThat(event.treasurerMemberId).isNull() // M5: treasurer из workspace-defaults; дефолтов нет → null
        assertThat(event.createdAt).isNotNull()
        // magic_token: 16 байт = 128 бит → 22 символа Base64-url (правило 4 AGENTS.md)
        assertThat(event.magicToken.length).isGreaterThanOrEqualTo(22)
        assertThat(event.magicToken.matches(Regex("^[A-Za-z0-9_-]+$"))).isTrue()
        assertThat(birthdayEventRepository.existsByMagicToken(event.magicToken)).isTrue()
        // TTL (решение M3): event_date UTC-полночь + 3 дня
        assertThat(event.magicTokenExpiresAt)
            .isEqualTo(LocalDate.of(2026, 5, 15).atStartOfDay(ZoneOffset.UTC).plusDays(3).toInstant())
    }

    @Test
    fun `создание события - високосный год — 29 февраля остаётся 29 февраля`() {
        val admin = createUser("leap-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val member = createMemberRaw(ws.id!!, "Февральский", LocalDate.of(2000, 2, 29))

        val event = eventService.createEvent(ws.id!!, member.id!!, 2024, admin.id!!) // 2024 — високосный

        assertThat(event.eventDate).isEqualTo(LocalDate.of(2024, 2, 29))
    }

    @Test
    fun `создание события - 29 февраля в невисокосный год → 28 февраля (конвенция M3)`() {
        val admin = createUser("feb28-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val member = createMemberRaw(ws.id!!, "Февральский", LocalDate.of(2000, 2, 29))

        val event = eventService.createEvent(ws.id!!, member.id!!, 2026, admin.id!!) // 2026 — невисокосный

        // 29 фев → 28 фев (последний день февраля; альтернатива 1 марта НЕ выбрана — решение M3)
        assertThat(event.eventDate).isEqualTo(LocalDate.of(2026, 2, 28))
        assertThat(event.magicTokenExpiresAt)
            .isEqualTo(LocalDate.of(2026, 2, 28).atStartOfDay(ZoneOffset.UTC).plusDays(3).toInstant())
    }

    @Test
    fun `создание события - дубль (member, year) → BirthdayEventDuplicateException, событие не создано`() {
        val admin = createUser("dup-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val member = createMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))

        eventService.createEvent(ws.id!!, member.id!!, 2026, admin.id!!)

        assertThatExceptionOfType(BirthdayEventDuplicateException::class.java)
            .isThrownBy { eventService.createEvent(ws.id!!, member.id!!, 2026, admin.id!!) }
        // другой год — не дубль (уникат (member, event_date))
        eventService.createEvent(ws.id!!, member.id!!, 2027, admin.id!!)
        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).hasSize(2)
    }

    @Test
    fun `создание события - UI POST new → redirect на список, событие в БД, flash`() {
        val admin = createUser("ui-create-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val member = createMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))

        mockMvc.perform(
            post("/workspaces/${ws.id}/events/new").session(session).with(csrf())
                .param("birthdayMemberId", member.id.toString())
                .param("year", "2026")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/workspaces/${ws.id}/events"))

        val events = birthdayEventRepository.findByWorkspaceId(ws.id!!)
        assertThat(events).hasSize(1)
        assertThat(events.single().eventDate).isEqualTo(LocalDate.of(2026, 5, 15))
        assertThat(events.single().status).isEqualTo(BirthdayEventStatus.UPCOMING)

        // список рендерит событие + кнопку запроса вишлиста (ADMIN)
        mockMvc.perform(get("/workspaces/${ws.id}/events").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("user/events/list"))
            .andExpect(content().string(containsString("Именинник")))
            .andExpect(content().string(containsString("Запросить вишлист")))
    }

    @Test
    fun `создание события - валидация формы — без именинника и без года → ошибки полей`() {
        val admin = createUser("ui-valid-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val member = createMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))

        // без именинника
        mockMvc.perform(
            post("/workspaces/${ws.id}/events/new").session(session).with(csrf())
                .param("year", "2026")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("admin/events/new"))
            .andExpect(model().attributeHasFieldErrors("form", "birthdayMemberId"))

        // без года
        mockMvc.perform(
            post("/workspaces/${ws.id}/events/new").session(session).with(csrf())
                .param("birthdayMemberId", member.id.toString())
        )
            .andExpect(status().isOk())
            .andExpect(view().name("admin/events/new"))
            .andExpect(model().attributeHasFieldErrors("form", "year"))

        assertThat(birthdayEventRepository.count()).isZero()
    }

    @Test
    fun `создание события - дубль через UI → ошибка поля year, событие не создано`() {
        val admin = createUser("ui-dup-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val member = createMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))
        eventService.createEvent(ws.id!!, member.id!!, 2026, admin.id!!)

        mockMvc.perform(
            post("/workspaces/${ws.id}/events/new").session(session).with(csrf())
                .param("birthdayMemberId", member.id.toString())
                .param("year", "2026")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("admin/events/new"))
            .andExpect(model().attributeHasFieldErrors("form", "year"))
            .andExpect(content().string(containsString("Событие на этот год уже существует")))

        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).hasSize(1)
    }

    // ------------------------------------------------------------------
    // Права доступа: не-ADMIN и чужой member → 403 (правило 1 AGENTS.md)
    // ------------------------------------------------------------------

    @Test
    fun `создание события - не-ADMIN → 403 на GET new и POST new и request-wish`() {
        val admin = createUser("admin403-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)

        val memberUser = createUser("member403-${UUID.randomUUID()}@example.com")
        val member = createMemberRaw(ws.id!!, "Коллега", LocalDate.of(1991, 1, 1), userId = memberUser.id)
        val sessionMember = login(memberUser.email)
        val event = eventService.createEvent(ws.id!!, member.id!!, 2026, admin.id!!)

        mockMvc.perform(get("/workspaces/${ws.id}/events/new").session(sessionMember))
            .andExpect(status().isForbidden())
        mockMvc.perform(
            post("/workspaces/${ws.id}/events/new").session(sessionMember).with(csrf())
                .param("birthdayMemberId", member.id.toString())
                .param("year", "2026")
        )
            .andExpect(status().isForbidden())
        mockMvc.perform(
            post("/workspaces/${ws.id}/events/${event.id}/request-wish").session(sessionMember).with(csrf())
        )
            .andExpect(status().isForbidden())

        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).hasSize(1) // только созданное админом
        assertThat(reload(event).status).isEqualTo(BirthdayEventStatus.UPCOMING) // request-wish не сработал
    }

    @Test
    fun `создание события - member чужого workspace → 403 (изоляция), событие не создано`() {
        val admin = createUser("admin-iso-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда А-${UUID.randomUUID()}")
        val wsA = workspaceOf(admin)

        val otherAdmin = createUser("admin-iso2-${UUID.randomUUID()}@example.com")
        val sessionOther = login(otherAdmin.email)
        createWorkspace(sessionOther, "Команда Б-${UUID.randomUUID()}")
        val wsB = workspaceRepository.findAll().first { it.id != wsA.id }
        val memberB = createMemberRaw(wsB.id!!, "Чужой коллега", LocalDate.of(1992, 2, 2))

        // админ A пытается создать событие для member'а workspace B → AccessDeniedException → 403
        mockMvc.perform(
            post("/workspaces/${wsA.id}/events/new").session(session).with(csrf())
                .param("birthdayMemberId", memberB.id.toString())
                .param("year", "2026")
        )
            .andExpect(status().isForbidden())

        assertThatExceptionOfType(AccessDeniedException::class.java)
            .isThrownBy { eventService.createEvent(wsA.id!!, memberB.id!!, 2026, admin.id!!) }

        assertThat(birthdayEventRepository.findByWorkspaceId(wsA.id!!)).isEmpty()
        assertThat(birthdayEventRepository.findByWorkspaceId(wsB.id!!)).isEmpty()
    }

    // ------------------------------------------------------------------
    // Ручной переход UPCOMING → WISH_REQUESTED (M3, admin-override до крона M4)
    // ------------------------------------------------------------------

    @Test
    fun `request-wish - UPCOMING → WISH_REQUESTED (admin), success-flash на списке`() {
        val admin = createUser("req-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val member = createMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))
        val event = eventService.createEvent(ws.id!!, member.id!!, 2026, admin.id!!)

        mockMvc.perform(
            post("/workspaces/${ws.id}/events/${event.id}/request-wish").session(session).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/workspaces/${ws.id}/events"))
        assertThat(reload(event).status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)

        // success-flash показывается на списке (ОДИН redirect → один flash-map;
        // два redirect'а на одну цель не проверяем вместе — getMatchingFlashMap
        // возвращает только ПЕРвый совпавший flash-map)
        mockMvc.perform(get("/workspaces/${ws.id}/events").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Вишлист запрошен")))
    }

    @Test
    fun `request-wish - переход не из UPCOMING → ошибка (service + flash на списке), статус не меняется`() {
        val admin = createUser("req2-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val member = createMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))
        val event = eventService.createEvent(ws.id!!, member.id!!, 2026, admin.id!!)
        // событие уже не UPCOMING (повторный/недопустимый переход)
        setStatus(event.id!!, BirthdayEventStatus.WISH_RECEIVED)

        // service-уровень детерминированно
        assertThatExceptionOfType(InvalidEventTransitionException::class.java)
            .isThrownBy { eventService.markWishRequested(event.id!!, ws.id!!, admin.id!!) }

        // UI: POST → redirect, flash-ошибка на списке (единственный redirect в тесте)
        mockMvc.perform(
            post("/workspaces/${ws.id}/events/${event.id}/request-wish").session(session).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
        mockMvc.perform(get("/workspaces/${ws.id}/events").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("только для события в статусе UPCOMING")))

        assertThat(reload(event).status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED) // не изменился
    }

    // ------------------------------------------------------------------
    // Anti-spoiler путь (b): именинник не видит свои АКТИВНЫЕ события (§7, правило 2)
    // ------------------------------------------------------------------

    @Test
    fun `anti-spoiler b - залогиненный именинник не видит своё активное событие, админ видит`() {
        val admin = createUser("spoiler-admin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)

        val bdayUser = createUser("spoiler-bday-${UUID.randomUUID()}@example.com")
        val bdayMember = createMemberRaw(ws.id!!, "Таинственный именинник", LocalDate.of(1988, 7, 7), userId = bdayUser.id)
        val event = eventService.createEvent(ws.id!!, bdayMember.id!!, 2026, admin.id!!)

        // админ видит событие
        mockMvc.perform(get("/workspaces/${ws.id}/events").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Таинственный именинник")))

        // залогиненный именинник (MEMBER) — НЕ видит своё активное событие (UPCOMING)
        val sessionBday = login(bdayUser.email)
        mockMvc.perform(get("/workspaces/${ws.id}/events").session(sessionBday))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString("Таинственный именинник"))))

        // сервисный уровень (фильтрация в СЕРВИСЕ, не только в шаблоне — правило 2 AGENTS.md)
        assertThat(eventService.listEventsForUser(ws.id!!, bdayUser.id!!)).isEmpty()
        assertThat(eventService.listEventsForUser(ws.id!!, admin.id!!)).hasSize(1)
        assertThat(event.id).isNotNull()
    }

    @Test
    fun `anti-spoiler b - скрываются все не-COMPLETED статусы, COMPLETED видно имениннику (решение M3)`() {
        val admin = createUser("spoiler-status-admin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val bdayUser = createUser("spoiler-status-bday-${UUID.randomUUID()}@example.com")
        val bdayMember = createMemberRaw(ws.id!!, "Именинник со статусами", LocalDate.of(1988, 7, 7), userId = bdayUser.id)
        val event = eventService.createEvent(ws.id!!, bdayMember.id!!, 2026, admin.id!!)
        val sessionBday = login(bdayUser.email)

        // все активные статусы (≠ COMPLETED) — скрыты от именинника
        for (status in listOf(
            BirthdayEventStatus.UPCOMING,
            BirthdayEventStatus.WISH_REQUESTED,
            BirthdayEventStatus.WISH_RECEIVED,
            BirthdayEventStatus.FUNDRAISING,
        )) {
            setStatus(event.id!!, status)
            assertThat(eventService.listEventsForUser(ws.id!!, bdayUser.id!!))
                .describedAs("status=$status должен быть скрыт от именинника")
                .isEmpty()
            mockMvc.perform(get("/workspaces/${ws.id}/events").session(sessionBday))
                .andExpect(content().string(not(containsString("Именинник со статусами"))))
        }

        // COMPLETED — имяннику ВИДНО (событие больше не «активно» — решение M3, задокументировано)
        setStatus(event.id!!, BirthdayEventStatus.COMPLETED)
        assertThat(eventService.listEventsForUser(ws.id!!, bdayUser.id!!)).hasSize(1)
        mockMvc.perform(get("/workspaces/${ws.id}/events").session(sessionBday))
            .andExpect(content().string(containsString("Именинник со статусами")))
    }

    // ------------------------------------------------------------------
    // Изоляция: события workspace'ов не смешиваются (§13.8, без RLS)
    // ------------------------------------------------------------------

    @Test
    fun `изоляция - чужой workspace → 403 на список, список своего workspace не содержит чужих событий`() {
        val adminA = createUser("iso-admin-a-${UUID.randomUUID()}@example.com")
        val sessionA = login(adminA.email)
        createWorkspace(sessionA, "Команда А-${UUID.randomUUID()}")
        val wsA = workspaceOf(adminA)
        val memberA = createMemberRaw(wsA.id!!, "Именинник А", LocalDate.of(1990, 5, 15))
        eventService.createEvent(wsA.id!!, memberA.id!!, 2026, adminA.id!!)

        val userB = createUser("iso-user-b-${UUID.randomUUID()}@example.com")
        val sessionB = login(userB.email)
        createWorkspace(sessionB, "Команда Б-${UUID.randomUUID()}")
        val wsB = workspaceRepository.findAll().first { it.id != wsA.id }
        val memberB = createMemberRaw(wsB.id!!, "Именинник Б", LocalDate.of(1991, 6, 6))
        eventService.createEvent(wsB.id!!, memberB.id!!, 2026, userB.id!!)

        // чужой workspace → 403 (не member)
        mockMvc.perform(get("/workspaces/${wsA.id}/events").session(sessionB))
            .andExpect(status().isForbidden())

        // свой список — только свои события
        mockMvc.perform(get("/workspaces/${wsB.id}/events").session(sessionB))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Именинник Б")))
            .andExpect(content().string(not(containsString("Именинник А"))))

        assertThat(eventService.listEventsForUser(wsB.id!!, userB.id!!))
            .singleElement()
            .extracting { it.birthdayMemberId }.isEqualTo(memberB.id)
    }

    @Test
    fun `список - сортировка по дате события (детерминированный порядок)`() {
        val admin = createUser("sort-admin-${UUID.randomUUID()}@example.com")
        val session = login(admin.email)
        createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val ws = workspaceOf(admin)
        val may = createMemberRaw(ws.id!!, "Май", LocalDate.of(1990, 5, 15))
        val mar = createMemberRaw(ws.id!!, "Март", LocalDate.of(1991, 3, 10))

        eventService.createEvent(ws.id!!, may.id!!, 2026, admin.id!!)
        eventService.createEvent(ws.id!!, mar.id!!, 2026, admin.id!!)

        val events = eventService.listEventsForUser(ws.id!!, admin.id!!)
        assertThat(events.map { it.eventDate })
            .containsExactly(LocalDate.of(2026, 3, 10), LocalDate.of(2026, 5, 15))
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
            .andExpect(redirectedUrl("/dashboard"))
    }

    private fun workspaceOf(user: User): Workspace {
        val workspaces = workspaceService.listWorkspacesForUser(user.id!!)
        assertThat(workspaces).isNotEmpty()
        return workspaces.single()
    }

    private fun createMemberRaw(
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
            }
        )

    private fun reload(event: BirthdayEvent): BirthdayEvent =
        birthdayEventRepository.findById(event.id!!).orElseThrow()

    /** Прямая смена статуса (для тестов FUNDRAISING/COMPLETED — логика крона M4/M6 не реализована). */
    private fun setStatus(eventId: Long, status: BirthdayEventStatus) {
        val managed = birthdayEventRepository.findById(eventId).orElseThrow()
        managed.status = status
        birthdayEventRepository.saveAndFlush(managed)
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