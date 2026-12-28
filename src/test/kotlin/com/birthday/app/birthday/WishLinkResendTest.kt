package com.birthday.app.birthday

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventService
import com.birthday.app.birthday.service.WishTokenConsumedException
import com.birthday.app.notification.NotificationContentBuilder
import com.birthday.app.notification.NotificationDispatcher
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.payment.repository.ContributionRepository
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
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * Интеграционные тесты одноразового magic_token вишлиста и перевыпуска ссылки
 * (PLAN.md §5 M7.3, §13.15, дефект §0.2 п.4 / UI 15): токен гасится после первого
 * успешного сохранения вишлиста (`magic_token_consumed_at`, V10); изменение пожелания —
 * только по новой ссылке.
 *
 * Сценарии:
 * - consumed-форма: GET/POST по погашенному токену → «Пожелание уже сохранено. Ссылка
 *   больше не действует» + кнопка «Запросить новую ссылку», данные вишлиста НЕ меняются,
 *   спойлеров нет (anti-spoiler путь (a): ни treasurer'а, ни текста вишлиста);
 * - self-service-перевыпуск `POST /wish/{token}/request-new`: новый magic_token + TTL
 *   (внешняя граница event_date + 3 дня сохраняется), consumed → NULL, WISH_REQUEST
 *   имениннику в outbox (следующий remind_no серии, письмо содержит ссылку НОВОГО токена);
 *   новая ссылка работает (GET/POST), старая — нет;
 * - defensive-гейты: request-new по непогашенному токену отклоняется, по токену события
 *   вне WISH_* — отклоняется; истёкший TTL — верхняя граница и для перевыпуска;
 * - admin-перевыпуск `POST /workspaces/{id}/events/{eid}/resend-wish-link`: новый токен
 *   + WISH_REQUEST с remind_no + 1, повторные перевыпуски не плодят дубли outbox
 *   (серия remind_no, уникат V7); не-ADMIN / чужой workspace → 403; FUNDRAISING → ошибка;
 *   истёкший TTL (eventDate ≥ 3 дней в прошлом) → flash-ошибка, токен/outbox не тронуты
 *   (M-2 ревью);
 * - регрессия 7.2 (§13.21): вишлист в окне + treasurer → сразу FUNDRAISING, токен
 *   погашен, но форма закрывается СТАТУСОМ («Приём пожеланий закрыт», без кнопки
 *   перевыпуска) — приоритет статус-гейта над consumed.
 *
 * События создаются ВРУЧНУГ через репозиторий; `event_date` = завтра (внешний TTL
 * event_date + 3 дня не истёк, окно сбора открыто при реальных часах — MutableClock
 * не нужен, паттерн TTL-продления — FundraisingTriggerTest). Rate-limit приподнят
 * @TestPropertySource (механика лимита request-new — WishRequestNewRateLimitTest).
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
class WishLinkResendTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var birthdayEventRepository: BirthdayEventRepository

    @Autowired
    private lateinit var notificationLogRepository: NotificationLogRepository

    @Autowired
    private lateinit var contributionRepository: ContributionRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var eventService: EventService

    @Autowired
    private lateinit var dispatcher: NotificationDispatcher

    @Autowired
    private lateinit var contentBuilder: NotificationContentBuilder

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        // Порядок важен из-за FK: notification_logs/contributions → birthday_events → members → workspaces → users
        notificationLogRepository.deleteAll()
        contributionRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Consumed-форма: GET/POST по погашенному токену
    // ------------------------------------------------------------------

    @Test
    fun `GET погашенного токена - «Пожелание уже сохранено» + кнопка перевыпуска, данные вишлиста и treasurer не рендерятся`() {
        val s = setupConsumedWish(wishText = "Хочу книгу")

        mockMvc.perform(get("/wish/${s.event.magicToken}"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Пожелание уже сохранено. Ссылка больше не действует")))
            .andExpect(content().string(containsString("Запросить новую ссылку")))
            // форма закрыта: ни radio, ни textarea, ни кнопки сабмита вишлиста
            .andExpect(content().string(not(containsString("type=\"radio\""))))
            .andExpect(content().string(not(containsString("<textarea"))))
            .andExpect(content().string(not(containsString("Сохранить пожелание"))))
            // anti-spoiler путь (a): ни treasurer'а, ни workspace, ни СОДЕРЖИМОГО вишлиста
            .andExpect(content().string(not(containsString("Секретный казначей"))))
            .andExpect(content().string(not(containsString(s.workspace.name))))
            .andExpect(content().string(not(containsString("Хочу книгу"))))
            .andExpect(model().attributeExists("token", "consumed"))
            .andExpect(model().attributeDoesNotExist("form", "birthdayMemberName", "closed", "success", "error"))
    }

    @Test
    fun `POST по погашенному токену - consumed-состояние, данные вишлиста не меняются`() {
        val s = setupConsumedWish(wishType = WishType.GIFT, wishText = "Первый вариант")

        mockMvc.perform(
            post("/wish/${s.event.magicToken}").with(csrf())
                .param("wishType", "MONEY")
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Пожелание уже сохранено. Ссылка больше не действует")))
            .andExpect(content().string(not(containsString("Спасибо! Пожелание сохранено"))))
            // consumed-состояние вместо перерисовки формы
            .andExpect(content().string(not(containsString("type=\"radio\""))))
            .andExpect(content().string(not(containsString("<textarea"))))

        val saved = reload(s.event.id!!)
        assertThat(saved.wishType).isEqualTo(WishType.GIFT) // первый сабмит сохранён, повтор не тронул
        assertThat(saved.wishText).isEqualTo("Первый вариант")
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
        assertThat(saved.magicTokenConsumedAt).isNotNull()
    }

    @Test
    fun `погашенный токен с истёкшим TTL - «Ссылка недействительна или устарела» (внешняя граница сохранена)`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        // токен погашен, но TTL истёк (event_date + 3 дня — верхняя граница, §5 M7.3 п.4)
        val event = newEventRaw(
            ws.id!!, bday.id!!, BirthdayEventStatus.WISH_RECEIVED,
            expiresAt = Instant.now().minusSeconds(3600),
            consumedAt = Instant.now().minusSeconds(7200),
        )

        mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ссылка недействительна или устарела")))

        // self-service-перевыпуск по истёкшему токену тоже отклоняется
        mockMvc.perform(
            post("/wish/${event.magicToken}/request-new").with(csrf())
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ссылка недействительна или устарела")))

        // токен не перевыпущен
        val saved = reload(event.id!!)
        assertThat(saved.magicToken).isEqualTo(event.magicToken)
        assertThat(saved.magicTokenConsumedAt).isNotNull()
    }

    // ------------------------------------------------------------------
    // Self-service-перевыпуск: POST /wish/{token}/request-new
    // ------------------------------------------------------------------

    @Test
    fun `self-service request-new - новый токен + TTL, consumed сброшен, WISH_REQUEST remind_no+1 с новой ссылкой, старая ссылка мертва`() {
        val s = setupConsumedWish(wishType = WishType.GIFT, wishText = "Хочу книгу")
        val oldToken = s.event.magicToken
        // первичное WISH_REQUEST (remind_no=0) — как ставит крон при переходе UPCOMING→WISH_REQUESTED
        dispatcher.enqueueWishRequest(reload(s.event.id!!), s.birthdayMember, remindNo = 0)

        mockMvc.perform(
            post("/wish/$oldToken/request-new").with(csrf())
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Новая ссылка запрошена")))

        // токен перевыпущен: новый magic_token, consumed сброшен, TTL — та же формула event_date + 3 дня
        val reissued = reload(s.event.id!!)
        assertThat(reissued.magicToken).isNotEqualTo(oldToken)
        assertThat(reissued.magicTokenConsumedAt).isNull()
        val expectedExpires = reissued.eventDate.atStartOfDay(ZoneOffset.UTC).plusDays(3).toInstant()
        assertThat(reissued.magicTokenExpiresAt).isEqualTo(expectedExpires)

        // outbox: WISH_REQUEST имениннику, remind_no = 1 — следующий в серии (0, 1, ...);
        // контент письма — ссылка НОВОГО токена (контент реконструируется sender'ом
        // по актуальному magic_token)
        val wishLogs = wishNotifications(s.event.id!!, s.birthdayMember.id!!)
        assertThat(wishLogs).hasSize(2)
        assertThat(wishLogs.map { it.remindNo }).containsExactlyInAnyOrder(0, 1)
        val resendLog = wishLogs.first { it.remindNo == 1 }
        assertThat(resendLog.status).isEqualTo(com.birthday.app.notification.model.NotificationStatus.PENDING)
        assertThat(contentBuilder.prepare(resendLog).content.link)
            .endsWith("/wish/${reissued.magicToken}")

        // новая ссылка РАБОТАЕТ: форма открыта с предзаполнением сохранённого вишлиста
        mockMvc.perform(get("/wish/${reissued.magicToken}"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(s.birthdayMember.displayName)))
            .andExpect(content().string(containsString("Хочу книгу"))) // textarea предзаполнен
        // и принимает редактирование (POST с новым токеном)
        mockMvc.perform(
            post("/wish/${reissued.magicToken}").with(csrf())
                .param("wishType", "GIFT")
                .param("wishText", "Новый вариант")
        )
            .andExpect(content().string(containsString("Спасибо! Пожелание сохранено")))
        val edited = reload(s.event.id!!)
        assertThat(edited.wishText).isEqualTo("Новый вариант")
        assertThat(edited.magicTokenConsumedAt).isNotNull() // снова погашен после сохранения

        // старая ссылка НЕ работает (значение magic_token заменено)
        mockMvc.perform(get("/wish/$oldToken"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ссылка недействительна или устарела")))
        mockMvc.perform(
            post("/wish/$oldToken").with(csrf()).param("wishType", "MONEY")
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ссылка недействительна или устарела")))
    }

    @Test
    fun `self-service request-new по НЕпогашенному токену - отклоняется (ссылка ещё действует), токен не изменён`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)

        mockMvc.perform(
            post("/wish/${event.magicToken}/request-new").with(csrf())
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ссылка действует — запрашивать новую не нужно")))

        val saved = reload(event.id!!)
        assertThat(saved.magicToken).isEqualTo(event.magicToken) // не перевыпущен
        assertThat(saved.magicTokenConsumedAt).isNull()
        // форма по-прежнему открыта
        mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(content().string(containsString("type=\"radio\"")))
    }

    @Test
    fun `self-service request-new по токену события вне WISH Received - отклоняется (форма закрыта статусом)`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        // погашен, но сбор уже идёт — перевыпуск бессмысленен (форма закрыта статусом)
        val event = newEventRaw(
            ws.id!!, bday.id!!, BirthdayEventStatus.FUNDRAISING,
            consumedAt = Instant.now(),
        )

        mockMvc.perform(
            post("/wish/${event.magicToken}/request-new").with(csrf())
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Приём пожеланий закрыт")))

        val saved = reload(event.id!!)
        assertThat(saved.magicToken).isEqualTo(event.magicToken) // не перевыпущен
    }

    // ------------------------------------------------------------------
    // Admin-перевыпуск: POST /workspaces/{id}/events/{eid}/resend-wish-link
    // ------------------------------------------------------------------

    @Test
    fun `admin resend - новый токен + WISH_REQUEST remind_no+1, success-flash - повторный перевыпуск даёт серию remind_no без дублей`() {
        val admin = createAdmin()
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val bday = newMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)
        // именинник сохранил вишлист → токен погашен (treasurer'а нет — сбор не стартовал)
        eventService.saveWish(reload(event.id!!).magicToken, WishType.GIFT, "Хочу книгу")
        val oldToken = reload(event.id!!).magicToken
        dispatcher.enqueueWishRequest(reload(event.id!!), bday, remindNo = 0)

        // первый перевыпуск: redirect на список + success-flash
        mockMvc.perform(
            post("/workspaces/${ws.id}/events/${event.id}/resend-wish-link").session(session).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/workspaces/${ws.id}/events"))

        val first = reload(event.id!!)
        assertThat(first.magicToken).isNotEqualTo(oldToken)
        assertThat(first.magicTokenConsumedAt).isNull()
        assertThat(first.wishText).isEqualTo("Хочу книгу") // вишлист сохранён, не тронут
        val firstLogs = wishNotifications(event.id!!, bday.id!!)
        assertThat(firstLogs.map { it.remindNo }).containsExactlyInAnyOrder(0, 1)

        // flash показывается на списке; кнопка «Новая ссылка вишлиста» видна админу
        mockMvc.perform(get("/workspaces/${ws.id}/events").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Новая ссылка вишлиста отправлена")))
            .andExpect(content().string(containsString("Новая ссылка вишлиста")))

        // новый токен работает: именинник редактирует вишлист по новой ссылке
        mockMvc.perform(get("/wish/${first.magicToken}"))
            .andExpect(content().string(containsString("Хочу книгу")))
        mockMvc.perform(
            post("/wish/${first.magicToken}").with(csrf())
                .param("wishType", "MONEY")
        )
            .andExpect(content().string(containsString("Спасибо! Пожелание сохранено")))
        assertThat(reload(event.id!!).wishType).isEqualTo(WishType.MONEY)

        // второй перевыпуск (токен снова погашен сохранением): remind_no = 2 — серия, БЕЗ дублей
        mockMvc.perform(
            post("/workspaces/${ws.id}/events/${event.id}/resend-wish-link").session(session).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
        val secondLogs = wishNotifications(event.id!!, bday.id!!)
        assertThat(secondLogs.map { it.remindNo }).containsExactlyInAnyOrder(0, 1, 2)
        // дублей одного remind_no нет (уникат V7 (event, member, type, remind_no))
        assertThat(secondLogs.groupingBy { it.remindNo }.eachCount().values).allMatch { it == 1 }
        // новый токен второго перевыпуска — снова рабочий, старый (first) мёртв
        val second = reload(event.id!!)
        assertThat(second.magicToken).isNotEqualTo(first.magicToken)
        assertThat(second.magicTokenConsumedAt).isNull()
        mockMvc.perform(get("/wish/${first.magicToken}"))
            .andExpect(content().string(containsString("Ссылка недействительна или устарела")))
    }

    @Test
    fun `admin resend - не-ADMIN member → 403, токен не изменён`() {
        val admin = createAdmin()
        val sessionAdmin = login(admin.email)
        val ws = createWorkspace(sessionAdmin, "Команда-${UUID.randomUUID()}")
        val memberUser = createUser("member-${UUID.randomUUID()}@example.com")
        newMemberRaw(ws.id!!, "Рядовой член", LocalDate.of(1991, 2, 2), userId = memberUser.id)
        val bday = newMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)
        eventService.saveWish(reload(event.id!!).magicToken, WishType.MONEY, null)
        val oldToken = reload(event.id!!).magicToken
        val sessionMember = login(memberUser.email)

        mockMvc.perform(
            post("/workspaces/${ws.id}/events/${event.id}/resend-wish-link").session(sessionMember).with(csrf())
        )
            .andExpect(status().isForbidden())

        val saved = reload(event.id!!)
        assertThat(saved.magicToken).isEqualTo(oldToken) // не перевыпущен
        assertThat(wishNotifications(event.id!!, bday.id!!)).isEmpty()
    }

    @Test
    fun `admin resend - чужой workspace → 403, токен не изменён`() {
        val adminA = createAdmin()
        val sessionA = login(adminA.email)
        val wsA = createWorkspace(sessionA, "Команда А-${UUID.randomUUID()}")
        val adminB = createAdmin()
        val sessionB = login(adminB.email)
        val wsB = createWorkspace(sessionB, "Команда Б-${UUID.randomUUID()}")
        val bdayB = newMemberRaw(wsB.id!!, "Именинник Б", LocalDate.of(1990, 5, 15))
        val eventB = newEventRaw(wsB.id!!, bdayB.id!!, BirthdayEventStatus.WISH_REQUESTED)
        eventService.saveWish(reload(eventB.id!!).magicToken, WishType.MONEY, null)
        val oldToken = reload(eventB.id!!).magicToken

        // админ workspace A перевыпускает ссылку события workspace B → 403 (изоляция, правило 1)
        mockMvc.perform(
            post("/workspaces/${wsB.id}/events/${eventB.id}/resend-wish-link").session(sessionA).with(csrf())
        )
            .andExpect(status().isForbidden())

        val saved = reload(eventB.id!!)
        assertThat(saved.magicToken).isEqualTo(oldToken)
    }

    @Test
    fun `admin resend - событие FUNDRAISING → flash-ошибка, токен не изменён`() {
        val admin = createAdmin()
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val bday = newMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))
        // погашен, но сбор уже идёт — форма закрыта статусом, перевыпуск отклоняется
        val event = newEventRaw(
            ws.id!!, bday.id!!, BirthdayEventStatus.FUNDRAISING,
            consumedAt = Instant.now(),
        )
        val oldToken = event.magicToken

        mockMvc.perform(
            post("/workspaces/${ws.id}/events/${event.id}/resend-wish-link").session(session).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
        mockMvc.perform(get("/workspaces/${ws.id}/events").session(session))
            .andExpect(content().string(containsString("Новая ссылка вишлиста возможна только")))

        val saved = reload(event.id!!)
        assertThat(saved.magicToken).isEqualTo(oldToken)
        assertThat(wishNotifications(event.id!!, bday.id!!)).isEmpty()
    }

    @Test
    fun `admin resend при истёкшем сроке вишлиста (eventDate в прошлом более 3 дней) - flash-ошибка, токен не перевыпущен, outbox не создан`() {
        val admin = createAdmin()
        val session = login(admin.email)
        val ws = createWorkspace(session, "Команда-${UUID.randomUUID()}")
        val bday = newMemberRaw(ws.id!!, "Именинник", LocalDate.of(1990, 5, 15))
        // Событие застряло в WISH_RECEIVED: eventDate 5 дней в прошлом → внешний TTL
        // (event_date + 3 дня) уже истёк. Перевыпуск выпустил бы сразу истёкший токен
        // и отправил бы мёртвую ссылку (M-2 ревью) — reissueWishLink отклоняет до мутаций.
        val eventDate = LocalDate.now().minusDays(5)
        val event = newEventRaw(
            ws.id!!, bday.id!!, BirthdayEventStatus.WISH_RECEIVED,
            expiresAt = eventDate.atStartOfDay(ZoneOffset.UTC).plusDays(3).toInstant(),
            consumedAt = Instant.now().minusSeconds(3600),
            eventDate = eventDate,
        )
        val oldToken = event.magicToken

        mockMvc.perform(
            post("/workspaces/${ws.id}/events/${event.id}/resend-wish-link").session(session).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/workspaces/${ws.id}/events"))

        // flash-ошибка на списке (вместо success-flash «Новая ссылка вишлиста отправлена»)
        mockMvc.perform(get("/workspaces/${ws.id}/events").session(session))
            .andExpect(content().string(containsString("Срок действия вишлиста истёк")))
            .andExpect(content().string(not(containsString("Новая ссылка вишлиста отправлена"))))

        // Токен НЕ перевыпущен: magic_token/consumed_at/TTL не изменены, outbox не создан
        val saved = reload(event.id!!)
        assertThat(saved.magicToken).isEqualTo(oldToken)
        assertThat(saved.magicTokenConsumedAt).isNotNull()
        assertThat(saved.magicTokenExpiresAt).isEqualTo(event.magicTokenExpiresAt)
        assertThat(wishNotifications(event.id!!, bday.id!!)).isEmpty()
    }

    // ------------------------------------------------------------------
    // Регрессия 7.2 (§13.21) + приоритет статус-гейта над consumed
    // ------------------------------------------------------------------

    @Test
    fun `регрессия 7_2 - вишлист в окне + treasurer → сразу FUNDRAISING, токен погашен, но форма закрывается СТАТУСОМ (без кнопки перевыпуска)`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val treasurer = newMemberRaw(ws.id!!, "Казначей")
        // event_date = завтра: окно сбора открыто (daysUntil ≤ startFundraisingDaysBefore=7
        // при реальных часах — формула крона §10/§13.5), treasurer назначен.
        val event = newEventRaw(
            ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED,
            eventDate = LocalDate.now().plusDays(1),
        )
        setTreasurer(event.id!!, treasurer.id!!)

        // сохранение вишлиста → НЕМЕДЛЕННЫЙ старт сбора (M7.2, §13.21) + токен погашен (M7.3)
        eventService.saveWish(reload(event.id!!).magicToken, WishType.MONEY, null)

        val saved = reload(event.id!!)
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        assertThat(saved.magicTokenConsumedAt).isNotNull() // токен всё равно погашен при сохранении

        // страница: форма закрыта СТАТУСОМ («Приём пожеланий закрыт»), consumed-ветка со
        // ссылкой-перевыпуском НЕ рендерится (перевыпуск для FUNDRAISING бессмысленен)
        mockMvc.perform(get("/wish/${saved.magicToken}"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Приём пожеланий закрыт")))
            .andExpect(content().string(not(containsString("Запросить новую ссылку"))))
            // definitive-признак: consumed-блок (сообщение + форма перевыпуска) не отрендерен
            .andExpect(content().string(not(containsString("Пожелание уже сохранено. Ссылка больше не действует"))))

        // POST по тому же токену — тоже статусное закрытие (приоритет статус-гейта, §13.15)
        mockMvc.perform(
            post("/wish/${saved.magicToken}").with(csrf()).param("wishType", "GIFT").param("wishText", "текст")
        )
            .andExpect(content().string(containsString("Приём пожеланий закрыт")))
        assertThat(reload(event.id!!).wishText).isNull() // данные не меняются
    }

    @Test
    fun `saveWish гасит токен - повторный вызов сервиса отклоняется WishTokenConsumedException`() {
        val s = setupConsumedWish(wishType = WishType.GIFT, wishText = "Первый вариант")

        assertThatExceptionOfType(WishTokenConsumedException::class.java)
            .isThrownBy { eventService.saveWish(s.event.magicToken, WishType.MONEY, null) }
            .withMessage("Пожелание уже сохранено. Ссылка больше не действует")

        val saved = reload(s.event.id!!)
        assertThat(saved.wishType).isEqualTo(WishType.GIFT) // данные не меняются
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Событие WISH_REQUESTED → saveWish без treasurer'а → WISH_RECEIVED + токен погашен. */
    private fun setupConsumedWish(
        wishType: WishType = WishType.GIFT,
        wishText: String? = null,
    ): ConsumedSetup {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Таинственный именинник")
        val treasurer = newMemberRaw(ws.id!!, "Секретный казначей")
        // treasurer НЕ назначается событию — сбор не стартует (событие остаётся WISH_RECEIVED).
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)
        eventService.saveWish(reload(event.id!!).magicToken, wishType, wishText)
        val saved = reload(event.id!!)
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
        assertThat(saved.magicTokenConsumedAt).isNotNull()
        return ConsumedSetup(ws, bday, treasurer, saved)
    }

    private class ConsumedSetup(
        val workspace: Workspace,
        val birthdayMember: WorkspaceMember,
        val treasurer: WorkspaceMember,
        val event: BirthdayEvent,
    )

    private fun wishNotifications(eventId: Long, memberId: Long): List<com.birthday.app.notification.model.NotificationLog> =
        notificationLogRepository.findAll().filter {
            it.eventId == eventId && it.memberId == memberId && it.type == NotificationType.WISH_REQUEST
        }.sortedBy { it.remindNo }

    private fun reload(eventId: Long): BirthdayEvent =
        birthdayEventRepository.findById(eventId).orElseThrow()

    private fun newWorkspaceRaw(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    private fun newMemberRaw(
        workspaceId: Long,
        displayName: String,
        birthDate: LocalDate = LocalDate.of(1990, 5, 15),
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
                email = "member-${UUID.randomUUID().toString().take(6)}@example.com"
            }
        )

    private fun newEventRaw(
        workspaceId: Long,
        birthdayMemberId: Long,
        status: BirthdayEventStatus,
        expiresAt: Instant = Instant.now().plusSeconds(86_400), // дефолт: TTL не истёк
        consumedAt: Instant? = null,
        eventDate: LocalDate = LocalDate.now().plusDays(1), // завтра: внешний TTL event_date+3д не истёк
    ): BirthdayEvent =
        birthdayEventRepository.saveAndFlush(
            BirthdayEvent().apply {
                this.workspaceId = workspaceId
                this.birthdayMemberId = birthdayMemberId
                this.status = status
                this.eventDate = eventDate
                magicToken = "wish-${UUID.randomUUID()}"
                magicTokenExpiresAt = expiresAt
                this.magicTokenConsumedAt = consumedAt
            }
        )

    private fun setTreasurer(eventId: Long, treasurerMemberId: Long) {
        val managed = reload(eventId)
        managed.treasurerMemberId = treasurerMemberId
        birthdayEventRepository.saveAndFlush(managed)
    }

    private fun createAdmin(): User = createUser("admin-${UUID.randomUUID()}@example.com")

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
                .param("birthDate", LocalDate.of(1990, 5, 15).toString())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
        return workspaceRepository.findAll().single { it.name == name }
    }

    companion object {
        const val PASSWORD = "password123"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
