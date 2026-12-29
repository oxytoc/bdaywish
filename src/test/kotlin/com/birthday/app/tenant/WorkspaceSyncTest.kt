package com.birthday.app.tenant

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.config.MutableClock
import com.birthday.app.config.PgAdvisoryLock
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.payment.model.PaymentStatus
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
 * Интеграционные тесты ручной синхронизации команды `POST /workspaces/{id}/sync`:
 * создание событий и счётчики во flash («Создано событий: N; сборов запущено: M;
 * пропущено (нет treasurer): K»), идемпотентность повторных прогонов (без дублей событий /
 * взносов / outbox), расчёт localToday в TZ команды (ДР прошёл в TZ команды → событие
 * следующего года; ДР сегодня в TZ команды → daysUntil=0), занятый advisory-лок крона
 * («Синхронизация уже идет, подождите» + успешный повтор после освобождения), rate-limit
 * (второй вызов в минуту — дружелюбный flash, не 500), изоляция (MEMBER / чужой workspace
 * → 403) и невалидный TZ команды (дружелюбная ошибка).
 *
 * Часы — @Primary [MutableClock] (паттерн FundraisingTriggerTest): детерминированный
 * localToday и sliding-окно rate-limit (advanceSeconds между прогонами). Лок занятости
 * эмулируется вложенным [PgAdvisoryLock.withTryLock] с другой JDBC-сессии (паттерн
 * AdvisoryLockTest) — параллельный прогон крона и синка не даёт двойной обработки.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class WorkspaceSyncTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var birthdayEventRepository: BirthdayEventRepository

    @Autowired
    private lateinit var contributionRepository: ContributionRepository

    @Autowired
    private lateinit var notificationLogRepository: NotificationLogRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @Autowired
    private lateinit var advisoryLock: PgAdvisoryLock

    @Autowired
    private lateinit var clock: MutableClock

    @TestConfiguration
    class Config {
        @Bean
        @Primary
        fun syncClock(): MutableClock = MutableClock(BASE_INSTANT)
    }

    @BeforeEach
    fun cleanDb() {
        clock.setTo(BASE_INSTANT)
        notificationLogRepository.deleteAll()
        contributionRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Успешный прогон: события + счётчики во flash
    // ------------------------------------------------------------------

    @Test
    fun `sync — ADMIN запускает синхронизацию — события создаются, flash со счётчиками`() {
        // BASE_INSTANT = 10.06.2026 10:00 MSK; ДР именинника 15.07 → daysUntil=35 (вне обоих окон).
        val s = setup(birthMonth = 7, birthDay = 15)

        postSync(s)

        val html = settingsHtml(s)
        // События создаются для всех member'ов без события на ближайший год (админ + именинник).
        assertThat(html).contains("Создано событий: 2; сборов запущено: 0; пропущено (нет treasurer): 0")
        val bdayEvent = bdayEvent(s)
        assertThat(bdayEvent.eventDate).isEqualTo(LocalDate.of(2026, 7, 15))
        assertThat(bdayEvent.status).isEqualTo(BirthdayEventStatus.UPCOMING)
        assertThat(notificationLogRepository.findAll()).isEmpty() // вне окна вишлиста — outbox пуст
    }

    // ------------------------------------------------------------------
    // Идемпотентность: повторные прогоны без дублей
    // ------------------------------------------------------------------

    @Test
    fun `sync — повторные прогоны без дублей событий, взносов и outbox (идемпотентность)`() {
        // ДР 15.06 → daysUntil=5 от 10.06: окно вишлиста (21) и окно сбора (7) наступили.
        val s = setup(birthMonth = 6, birthDay = 15, withTreasurer = true)

        // Прогон 1: создание события + переход UPCOMING → WISH_REQUESTED + WISH_REQUEST outbox.
        postSync(s)
        val event = bdayEvent(s)
        assertThat(event.eventDate).isEqualTo(LocalDate.of(2026, 6, 15))
        assertThat(event.status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
        assertThat(outboxCount(event.id!!, s.bdayMember.id!!, NotificationType.WISH_REQUEST)).isEqualTo(1)

        // Прогон 2 (+61s — rate-limit): WISH_REQUESTED + treasurer → FUNDRAISING + взносы + outbox.
        clock.advanceSeconds(61)
        postSync(s)
        assertThat(reload(event.id!!).status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        val payers = contributionRepository.findByEventIdAndStatus(event.id!!, PaymentStatus.PENDING)
        assertThat(payers).hasSize(2) // все члены команды кроме именинника: админ + казначей
        assertThat(outboxCount(event.id!!, s.adminMember.id!!, NotificationType.FUNDRAISING_START)).isEqualTo(1)
        assertThat(outboxCount(event.id!!, s.treasurerMember!!.id!!, NotificationType.FUNDRAISING_START)).isEqualTo(1)

        // Прогоны 3 и 4 (+61s каждый): серия напоминаний (remind_no 1, 2) — событие НЕ
        // пересоздаётся, взносы НЕ дублируются, outbox НЕ дублируется по уникат-ключу.
        clock.advanceSeconds(61)
        postSync(s)
        clock.advanceSeconds(61)
        postSync(s)

        assertThat(birthdayEventRepository.findByWorkspaceId(s.ws.id!!)).hasSize(3) // админ + именинник + казначей
        assertThat(contributionRepository.findByEventIdAndStatus(event.id!!, PaymentStatus.PENDING)).hasSize(2)
        assertThat(outboxCount(event.id!!, s.bdayMember.id!!, NotificationType.WISH_REQUEST)).isEqualTo(1)
        assertThat(outboxCount(event.id!!, s.adminMember.id!!, NotificationType.FUNDRAISING_START)).isEqualTo(1)
        assertThat(outboxCount(event.id!!, s.treasurerMember!!.id!!, NotificationType.FUNDRAISING_START)).isEqualTo(1)
        // Напоминания — серия remind_no (по дизайну M5), дубля одного remind_no нет:
        val adminPayer = s.adminMember.id!!
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                event.id!!, adminPayer, NotificationType.PAYMENT_REMINDER, 1,
            ),
        ).isNotNull()
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                event.id!!, adminPayer, NotificationType.PAYMENT_REMINDER, 2,
            ),
        ).isNotNull()
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                event.id!!, adminPayer, NotificationType.PAYMENT_REMINDER, 3,
            ),
        ).isNull()
    }

    @Test
    fun `sync — сбор без treasurer'а — счётчик «пропущено», событие остаётся WISH_REQUESTED`() {
        val s = setup(birthMonth = 6, birthDay = 15, withTreasurer = false)

        // Прогон 1: создание событий (админ + именинник) + WISH_REQUESTED. Flash потребляется
        // GET'ом (как в реальном UI: каждый редирект ведёт на страницу с flash).
        postSync(s)
        assertThat(settingsHtml(s)).contains("Создано событий: 2; сборов запущено: 0; пропущено (нет treasurer): 0")
        // Прогон 2 (+61s): окно сбора наступило, но treasurer не назначен → skip (переход не выполнен).
        clock.advanceSeconds(61)
        postSync(s)

        val html = settingsHtml(s)
        assertThat(html).contains("Создано событий: 0; сборов запущено: 0; пропущено (нет treasurer): 1")
        val event = bdayEvent(s)
        assertThat(event.status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
        assertThat(contributionRepository.findByEventIdAndStatus(event.id!!, PaymentStatus.PENDING)).isEmpty()
    }

    // ------------------------------------------------------------------
    // TZ-расчёт: localToday в часовом поясе команды
    // ------------------------------------------------------------------

    @Test
    fun `sync — ДР прошёл в TZ команды — событие создаётся на следующий год (UPCOMING)`() {
        // 15.06.2026 21:30 UTC = 16.06.2026 00:30 MSK — локальная дата команды уже 16 июня,
        // а ДР 15 июня «вчера» по TZ команды. При ошибке TZ (UTC-дата 15.06) создалось бы
        // событие 15.06.2026 с daysUntil=0 и переходом в окно — тест это ловит.
        clock.setTo(Instant.parse("2026-06-15T21:30:00Z"))
        val s = setup(birthMonth = 6, birthDay = 15)

        postSync(s)

        val bdayEvent = bdayEvent(s)
        assertThat(bdayEvent.eventDate).isEqualTo(LocalDate.of(2027, 6, 15)) // ближайший ДР — следующий год
        assertThat(bdayEvent.status).isEqualTo(BirthdayEventStatus.UPCOMING) // daysUntil=364 — вне окна
        assertThat(notificationLogRepository.findAll()).isEmpty() // вишлист не запрошен
    }

    @Test
    fun `sync — ДР сегодня в TZ команды — событие на этот год, daysUntil=0 → WISH_REQUESTED`() {
        // 15.06.2026 21:30 UTC = 16.06.2026 00:30 MSK — локальная дата команды 16 июня.
        clock.setTo(Instant.parse("2026-06-15T21:30:00Z"))
        val s = setup(birthMonth = 6, birthDay = 16) // ДР «сегодня» по TZ команды

        postSync(s)

        val bdayEvent = bdayEvent(s)
        assertThat(bdayEvent.eventDate).isEqualTo(LocalDate.of(2026, 6, 16)) // этот год: дата >= localToday
        assertThat(bdayEvent.status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED) // daysUntil=0 <= 21
        assertThat(outboxCount(bdayEvent.id!!, s.bdayMember.id!!, NotificationType.WISH_REQUEST)).isEqualTo(1)
    }

    // ------------------------------------------------------------------
    // Advisory-лок: занят крона — дружелюбное сообщение, без двойной обработки
    // ------------------------------------------------------------------

    @Test
    fun `sync — advisory-лок занят (крон) — flash «Синхронизация уже идет, подождите», после освобождения — успешный sync`() {
        val s = setup(birthMonth = 7, birthDay = 15)

        // Лок CRON_KEY удерживается ДРУГОЙ JDBC-сессией (тест-поток взял соединение из пула —
        // как другой инстанс/крон); MockMvc выполняется на том же потоке, вложенный try-lock
        // синка берёт второе соединение → pg_try_advisory_lock=false → BUSY (паттерн
        // AdvisoryLockTest). Параллельный прогон крона и синка не даёт двойной обработки.
        advisoryLock.withTryLock(PgAdvisoryLock.CRON_LOCK_KEY) {
            postSync(s) // редирект — НЕ 500
        }

        val html = settingsHtml(s)
        assertThat(html).contains("Синхронизация уже идет, подождите")
        // Обработки под занятым локом НЕ было — событий не создано (дублей тоже нет).
        assertThat(birthdayEventRepository.findByWorkspaceId(s.ws.id!!)).isEmpty()

        // После освобождения лока — успешный прогон (+61s — окно rate-limit).
        clock.advanceSeconds(61)
        postSync(s)
        val html2 = settingsHtml(s)
        assertThat(html2).contains("Создано событий: 2")
        assertThat(birthdayEventRepository.findByWorkspaceId(s.ws.id!!)).hasSize(2)
    }

    // ------------------------------------------------------------------
    // Rate-limit: второй вызов в минуту — дружелюбный flash, не 500
    // ------------------------------------------------------------------

    @Test
    fun `sync — второй вызов в минуту — flash о лимите, повторная обработка не идёт`() {
        val s = setup(birthMonth = 7, birthDay = 15)

        postSync(s) // первый прогон — успешный (события админа и именинника созданы)
        assertThat(settingsHtml(s)).contains("Создано событий: 2") // flash потреблён GET'ом
        newMember(s.ws.id!!, "Вторая коллега", LocalDate.of(1992, 2, 2)) // после первого прогона — без события

        // Второй вызов сразу — sliding-окно 60s не истекло → RATE_LIMITED.
        postSync(s)
        val html = settingsHtml(s)
        assertThat(html).contains("не чаще одного раза в минуту")

        // Повторная обработка НЕ шла: у нового member'а события нет (число событий прежнее).
        assertThat(birthdayEventRepository.findByWorkspaceId(s.ws.id!!)).hasSize(2)
    }

    // ------------------------------------------------------------------
    // Изоляция и ошибки
    // ------------------------------------------------------------------

    @Test
    fun `sync — MEMBER получает 403, синхронизация не выполняется`() {
        val s = setup(birthMonth = 7, birthDay = 15)
        val memberUser = createUser()
        newMember(s.ws.id!!, "Рядовой коллега", LocalDate.of(1990, 5, 5), userId = memberUser.id)
        val memberSession = login(memberUser.email)

        mockMvc.perform(post(syncPath(s)).session(memberSession).with(csrf()))
            .andExpect(status().isForbidden())

        assertThat(birthdayEventRepository.findByWorkspaceId(s.ws.id!!)).isEmpty()
    }

    @Test
    fun `sync — чужой workspace (не member) получает 403`() {
        val s = setup(birthMonth = 7, birthDay = 15)
        val outsider = createUser()

        mockMvc.perform(post(syncPath(s)).session(login(outsider.email)).with(csrf()))
            .andExpect(status().isForbidden())

        assertThat(birthdayEventRepository.findByWorkspaceId(s.ws.id!!)).isEmpty()
    }

    @Test
    fun `sync — невалидный TZ команды — дружелюбная ошибка, без 500 и без обработки`() {
        val s = setup(birthMonth = 7, birthDay = 15)
        val ws = workspaceRepository.findById(s.ws.id!!).orElseThrow()
        ws.timezone = "Europe/Mars"
        workspaceRepository.saveAndFlush(ws)

        postSync(s) // редирект — НЕ 500
        val html = settingsHtml(s)
        assertThat(html).contains("Некорректный часовой пояс команды")
        assertThat(birthdayEventRepository.findByWorkspaceId(s.ws.id!!)).isEmpty()
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн WorkspaceSettingsTest)
    // ------------------------------------------------------------------

    private class Setup(
        val ws: Workspace,
        val adminMember: WorkspaceMember,
        val bdayMember: WorkspaceMember,
        val treasurerMember: WorkspaceMember?,
        val adminSession: MockHttpSession,
    )

    /**
     * Workspace (TZ Europe/Moscow; defaults: askWishDaysBefore=21, startFundraisingDaysBefore=7,
     * defaultAmount=500) + ADMIN-member (acting) + именинник + опционально казначей
     * (treasurer — через workspace-defaults: подтянется в создаваемое событие при sync).
     */
    private fun setup(
        birthMonth: Int,
        birthDay: Int,
        withTreasurer: Boolean = false,
    ): Setup {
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
        val bdayMember = newMember(ws.id!!, "Именинник", LocalDate.of(1990, birthMonth, birthDay))
        var treasurer: WorkspaceMember? = null
        if (withTreasurer) {
            val treasurerUser = createUser()
            treasurer = newMember(ws.id!!, "Казначей", LocalDate.of(1988, 3, 3), userId = treasurerUser.id)
            val managed = workspaceRepository.findById(ws.id!!).orElseThrow()
            managed.defaultTreasurerMemberId = treasurer.id
            workspaceRepository.saveAndFlush(managed)
        }
        return Setup(ws, adminMember, bdayMember, treasurer, login(adminUser.email))
    }

    private fun syncPath(s: Setup) = "/workspaces/${s.ws.id}/sync"

    private fun settingsPath(s: Setup) = "/workspaces/${s.ws.id}/settings"

    private fun postSync(s: Setup) {
        mockMvc.perform(post(syncPath(s)).session(s.adminSession).with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(settingsPath(s)))
    }

    /** GET страницы настроек (потребляет flash предыдущего POST) и возвращает HTML. */
    private fun settingsHtml(s: Setup): String =
        mockMvc.perform(get(settingsPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

    private fun bdayEvent(s: Setup): BirthdayEvent =
        birthdayEventRepository.findByWorkspaceId(s.ws.id!!)
            .first { it.birthdayMemberId == s.bdayMember.id }

    private fun reload(eventId: Long): BirthdayEvent =
        birthdayEventRepository.findById(eventId).orElseThrow()

    private fun outboxCount(eventId: Long, memberId: Long, type: NotificationType): Long =
        notificationLogRepository.countByEventIdAndMemberIdAndType(eventId, memberId, type)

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
                .param("password", PASSWORD),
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

        /** 10.06.2026 10:00 MSK — «локальное утро» рабочей даты тестов. */
        val BASE_INSTANT: Instant = Instant.parse("2026-06-10T07:00:00Z")

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
