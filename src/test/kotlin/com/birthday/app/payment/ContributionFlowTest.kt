package com.birthday.app.payment

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.scheduler.BirthdayCron
import com.birthday.app.birthday.service.EventService
import com.birthday.app.birthday.service.FundraisingStartResult
import com.birthday.app.config.MutableClock
import com.birthday.app.notification.NotificationContentBuilder
import com.birthday.app.notification.NotificationDispatcher
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.payment.service.MarkSentResult
import com.birthday.app.payment.service.PaymentDetailsResolver
import com.birthday.app.payment.service.PaymentService
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * Интеграционные тесты сборов (PLAN.md §5 M5, §4.5, §6 сценарий 3, решения §13.2/§13.10/§13.11):
 * создание взносов (все кроме именинника, amount=default, payment_token ≥128 бит уникальный,
 * идемпотентность), хук крона FUNDRAISING → взносы + FUNDRAISING_START (remind_no=0, контент:
 * сумма/реквизиты/ссылка /pay/{token}; текст пожелания GIFT / «пожелание не указано»),
 * treasurer-null skip (§4.4), treasurer из workspace-defaults при создании события,
 * напоминания PAYMENT_REMINDER с инкрементом remind_no + дедуп дня, идемпотентность outbox,
 * jsonb round-trip custom_payment_details + приоритет override над реквизитами workspace.
 *
 * Ревью M5 (MINOR): в день перехода в FUNDRAISING PAYMENT_REMINDER НЕ ставится — только
 * FUNDRAISING_START, напоминание со следующего дня (MINOR-3); «Через N дн.» в контенте —
 * по дате в TZ workspace, не UTC (MINOR-6); явные ассерты контента PAYMENT_REMINDER,
 * включая ссылку СВОЕГО /pay/{token} (MINOR-7c).
 *
 * Часы — @Primary [MutableClock] (паттерн BirthdayCronTest): [setClockMoscow] ставит локальное
 * время Europe/Moscow; триггеры @Scheduled выключены (test-yml) — cron дёргается вручную.
 * Дедуп-карта крона in-memory; каждый тест со своим workspace.
 */
@SpringBootTest
@Testcontainers
class ContributionFlowTest {

    @Autowired private lateinit var cron: BirthdayCron
    @Autowired private lateinit var eventService: EventService
    @Autowired private lateinit var paymentService: PaymentService
    @Autowired private lateinit var dispatcher: NotificationDispatcher
    @Autowired private lateinit var detailsResolver: PaymentDetailsResolver
    @Autowired private lateinit var contentBuilder: NotificationContentBuilder
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var contributionRepository: ContributionRepository
    @Autowired private lateinit var notificationLogRepository: NotificationLogRepository
    @Autowired private lateinit var clock: MutableClock

    @TestConfiguration
    class Config {
        @Bean @Primary fun paymentClock(): MutableClock = MutableClock(BASE_INSTANT)
    }

    @BeforeEach
    fun cleanDb() {
        clock.setTo(BASE_INSTANT)
        // Порядок важен из-за FK: contributions/notification_logs → birthday_events → members → workspaces
        notificationLogRepository.deleteAll()
        contributionRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Создание взносов
    // ------------------------------------------------------------------

    @Test
    fun `создание взносов — все кроме именинника, amount=default, payment_token ≥128 бит уникальный`() {
        val ws = createWorkspace()
        val bday = createMember(ws.id!!, "Именинник")
        val payer1 = createMember(ws.id!!, "Плательщик 1")
        val payer2 = createMember(ws.id!!, "Плательщик 2")
        val event = createEvent(ws.id!!, bday.id!!, 2026)

        val contributions = paymentService.createContributionsForEvent(event)

        assertThat(contributions).hasSize(2) // все кроме именинника (anti-spoiler, §7)
        val payerIds = contributions.map { it.payerMemberId }.toSet()
        assertThat(payerIds).containsExactlyInAnyOrder(payer1.id, payer2.id)
        assertThat(payerIds).doesNotContain(bday.id)
        for (c in contributions) {
            assertThat(c.amount).isEqualTo(ws.defaultAmount) // 500 — дефолт §4.2
            assertThat(c.status).isEqualTo(PaymentStatus.PENDING)
            // 16 байт = 128 бит → ≥22 символа Base64-url (правило 4 AGENTS.md)
            assertThat(c.paymentToken.length).isGreaterThanOrEqualTo(22)
            assertThat(c.paymentToken.matches(Regex("^[A-Za-z0-9_-]+$"))).isTrue()
            assertThat(contributionRepository.existsByPaymentToken(c.paymentToken)).isTrue()
        }
        assertThat(contributions.map { it.paymentToken }.distinct()).hasSize(2) // токены уникальны
    }

    @Test
    fun `создание взносов — повторный запуск идемпотентен (без дублей, уникат V6)`() {
        val ws = createWorkspace()
        val bday = createMember(ws.id!!, "Именинник")
        createMember(ws.id!!, "Плательщик")
        val event = createEvent(ws.id!!, bday.id!!, 2026)

        val first = paymentService.createContributionsForEvent(event)
        val keysFirst = first.map { it.paymentToken to it.payerMemberId }.toSet()
        val second = paymentService.createContributionsForEvent(event)

        assertThat(second).hasSize(first.size)
        assertThat(contributionRepository.count()).isEqualTo(first.size.toLong())
        // Те же плательщики и те же токены (существующие взносы сохранены, новых не создано)
        assertThat(second.map { it.paymentToken to it.payerMemberId }.toSet()).isEqualTo(keysFirst)
    }

    @Test
    fun `createEvent проставляет treasurer из workspace-defaults, без дефолта — null`() {
        val ws = createWorkspace()
        val treasurer = appointTreasurer(ws.id!!, "Treasurer Default")
        val bday = createMember(ws.id!!, "Именинник")

        val event = eventService.createEventInternal(ws.id!!, bday.id!!, 2026)
        assertThat(event.treasurerMemberId).isEqualTo(treasurer.id)

        // Workspace без дефолтного treasurer'а → treasurer события null (M5: FUNDRAISING без него
        // кроном пропускается — §4.4)
        val ws2 = createWorkspace()
        val bday2 = createMember(ws2.id!!, "Именинник 2")
        val event2 = eventService.createEventInternal(ws2.id!!, bday2.id!!, 2026)
        assertThat(event2.treasurerMemberId).isNull()
    }

    // ------------------------------------------------------------------
    // Хук крона: переход FUNDRAISING → взносы + FUNDRAISING_START
    // ------------------------------------------------------------------

    @Test
    fun `хук крона — переход в FUNDRAISING создаёт взносы + FUNDRAISING_START всем плательщикам (remind_no=0)`() {
        val ws = createWorkspace()
        val treasurer = appointTreasurer(ws.id!!, "Treasurer Hook")
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20) // days_until=5 ≤ 7
        val payer = createMember(ws.id!!, "Плательщик", month = 7, day = 1)
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.WISH_REQUESTED)
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        val updated = reload(event.id!!)
        assertThat(updated.status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        // Взносы: treasurer + payer (ВСЕ кроме именинника)
        val contributions = contributionRepository.findByEventIdOrderByPayerMemberIdAsc(event.id!!)
        assertThat(contributions.map { it.payerMemberId })
            .containsExactlyInAnyOrder(treasurer.id, payer.id)
        // FUNDRAISING_START remind_no=0 каждому плательщику (не имениннику)
        for (payerMember in listOf(treasurer, payer)) {
            val log = notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                event.id!!, payerMember.id!!, NotificationType.FUNDRAISING_START, 0,
            )
            assertThat(log).describedAs("FUNDRAISING_START для member=${payerMember.id}").isNotNull()
            // Контент: сумма, реквизиты workspace, ссылка /pay/{token} (§6 сценарий 3)
            val prepared = contentBuilder.prepare(log!!)
            assertThat(prepared.content.text).contains("500 ₽")
            assertThat(prepared.content.text).contains("СБП")
            assertThat(prepared.content.text).contains(ws.paymentAccount!!)
            assertThat(prepared.content.link)
                .endsWith("/pay/${contributionFor(event.id!!, payerMember.id!!).paymentToken}")
            assertThat(prepared.recipient.displayName).isEqualTo(payerMember.displayName)
        }
        // Имениннику FUNDRAISING_START НЕ уходит (anti-spoiler: ссылок /pay на него нет)
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                event.id!!, bday.id!!, NotificationType.FUNDRAISING_START, 0,
            ),
        ).isNull()
    }

    @Test
    fun `контент FUNDRAISING_START — WISH_RECEIVED(GIFT) — текст пожелания в тексте`() {
        val ws = createWorkspace()
        appointTreasurer(ws.id!!, "Treasurer Gift")
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20)
        val payer = createMember(ws.id!!, "Плательщик", month = 7, day = 1)
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.WISH_RECEIVED, wishType = WishType.GIFT, wishText = "Книга «Мечта»")
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        val log = notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
            event.id!!, payer.id!!, NotificationType.FUNDRAISING_START, 0,
        )!!
        val text = contentBuilder.prepare(log).content.text
        assertThat(text).contains("Книга «Мечта»")
        assertThat(text).contains("подарок")
    }

    @Test
    fun `контент FUNDRAISING_START — WISH_REQUESTED (нет ответа) — MONEY + «пожелание не указано»`() {
        val ws = createWorkspace()
        appointTreasurer(ws.id!!, "Treasurer NoAnswer")
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20)
        val payer = createMember(ws.id!!, "Плательщик", month = 7, day = 1)
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.WISH_REQUESTED, wishType = null) // нет ответа
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        val updated = reload(event.id!!)
        assertThat(updated.wishType).isEqualTo(WishType.MONEY) // §13.2
        val log = notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
            event.id!!, payer.id!!, NotificationType.FUNDRAISING_START, 0,
        )!!
        val text = contentBuilder.prepare(log).content.text
        assertThat(text).contains("Пожелание не указано — собираем деньгами")
        assertThat(text).contains("500 ₽")
    }

    @Test
    fun `контент FUNDRAISING_START — приоритет override (custom_payment_details) над реквизитами workspace`() {
        val ws = createWorkspace() // реквизиты: СБП +7 900 123-45-67, банк «Банк команды»
        appointTreasurer(ws.id!!, "Treasurer Override")
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20)
        val payer = createMember(ws.id!!, "Плательщик", month = 7, day = 1)
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        val managed = reload(event.id!!)
        managed.customPaymentDetails = mapOf(
            "method" to "CARD",
            "account" to "1234 56**",
            "bank" to "Личный банк treasurer'а",
        )
        managed.status = BirthdayEventStatus.WISH_RECEIVED
        managed.wishType = WishType.MONEY
        birthdayEventRepository.saveAndFlush(managed)
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        val log = notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
            event.id!!, payer.id!!, NotificationType.FUNDRAISING_START, 0,
        )!!
        val text = contentBuilder.prepare(log).content.text
        assertThat(text).contains("Карта 1234 56** (Личный банк treasurer'а)")
        assertThat(text).doesNotContain(ws.paymentAccount!!) // override вытеснил реквизиты workspace
        assertThat(text).doesNotContain("Банк команды")
    }

    @Test
    fun `контент FUNDRAISING_START — «Через N дней» считается по дате в TZ workspace (Europe Moscow, не UTC) (MINOR-6)`() {
        val ws = createWorkspace() // timezone = Europe/Moscow
        appointTreasurer(ws.id!!, "Treasurer TZ")
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20)
        val payer = createMember(ws.id!!, "Плательщик", month = 7, day = 1)
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.FUNDRAISING)
        paymentService.createContributionsForEvent(reload(event.id!!))
        dispatcher.enqueueFundraisingStart(reload(event.id!!), payer)
        val log = notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
            event.id!!, payer.id!!, NotificationType.FUNDRAISING_START, 0,
        )!!

        // Граница полночи: 2026-06-15T23:30Z = 2026-06-16 02:30 MSK — moscow-дата уже следующая.
        // «Через N дн.» — от moscow-даты 06-16 до 06-20 = 4 (UTC-дата 06-15 дала бы 5).
        clock.setTo(Instant.parse("2026-06-15T23:30:00Z"))
        val text = contentBuilder.prepare(log).content.text
        assertThat(text).contains("Через 4 дн.")
        assertThat(text).doesNotContain("Через 5 дн.")
    }

    @Test
    fun `контент PAYMENT_REMINDER — «вы ещё не отметили перевод», сумма, эффективные реквизиты, ссылка СВОЕГО pay-токена (MINOR-7)`() {
        val ws = createWorkspace() // реквизиты: СБП +7 900 123-45-67, банк «Банк команды»
        val treasurer = appointTreasurer(ws.id!!, "Treasurer Reminder Content")
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20)
        val payer = createMember(ws.id!!, "Плательщик", month = 7, day = 1)
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.FUNDRAISING)
        paymentService.createContributionsForEvent(reload(event.id!!)) // взносы PENDING: treasurer + payer

        setClockMoscow(LOCAL_TODAY, hour = 10)
        cron.run() // событие уже в FUNDRAISING → PAYMENT_REMINDER remind 1 treasurer'у и плательщику

        val log = reminders(event.id!!, payer.id!!, remindNo = 1)!!
        val prepared = contentBuilder.prepare(log)
        val text = prepared.content.text
        // Явные ассерты контента reminder-ветки
        assertThat(text).contains("вы ещё не отметили перевод")
        assertThat(text).contains("500 ₽") // сумма взноса
        assertThat(text).contains("СБП") // эффективные реквизиты (override нет → workspace)
        assertThat(text).contains(ws.paymentAccount!!)
        assertThat(text).contains(ws.paymentBankName!!)
        // Ссылка — СВОЙ payment_token плательщика, а не чужой (treasurer'а)
        assertThat(prepared.content.link)
            .endsWith("/pay/${contributionFor(event.id!!, payer.id!!).paymentToken}")
        assertThat(prepared.content.link)
            .doesNotEndWith("/pay/${contributionFor(event.id!!, treasurer.id!!).paymentToken}")
        assertThat(prepared.recipient.displayName).isEqualTo(payer.displayName)
    }

    @Test
    fun `custom_payment_details — jsonb round-trip (сохранение и чтение Map) + per-field fallback resolver'а`() {
        val ws = createWorkspace()
        val bday = createMember(ws.id!!, "Именинник")
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        val details = mapOf<String, Any>("method" to "CARD", "account" to "9876 54**", "bank" to "Банк X")

        val managed = reload(event.id!!)
        managed.customPaymentDetails = details
        birthdayEventRepository.saveAndFlush(managed)

        val reloaded = reload(event.id!!)
        assertThat(reloaded.customPaymentDetails).isEqualTo(details)

        // Полный override: method/account/bank из jsonb
        val full = detailsResolver.resolve(reloaded, ws)
        assertThat(full.method).isEqualTo(PaymentMethodType.CARD)
        assertThat(full.account).isEqualTo("9876 54**")
        assertThat(full.bank).isEqualTo("Банк X")

        // Частичный override (только account): method/bank — из workspace (per-field fallback)
        val partialManaged = reload(event.id!!)
        partialManaged.customPaymentDetails = mapOf("account" to "1111 22**")
        birthdayEventRepository.saveAndFlush(partialManaged)
        val partial = detailsResolver.resolve(reload(event.id!!), ws)
        assertThat(partial.method).isEqualTo(PaymentMethodType.PHONE_SBP) // из workspace
        assertThat(partial.account).isEqualTo("1111 22**") // override
        assertThat(partial.bank).isEqualTo(ws.paymentBankName) // из workspace
    }

    // ------------------------------------------------------------------
    // treasurer == null: переход пропускается (§4.4)
    // ------------------------------------------------------------------

    @Test
    fun `treasurer null — кроном переход НЕ выполняется (событие остаётся WISH_*), взносов и уведомлений нет`() {
        val ws = createWorkspace() // БЕЗ дефолтного treasurer'а
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20) // days_until=5 ≤ 7
        val payer = createMember(ws.id!!, "Плательщик", month = 7, day = 1)
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.WISH_REQUESTED)
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        // Событие осталось в WISH_REQUESTED (skip + log, НЕ исключение — остальные события обрабатываются)
        assertThat(reload(event.id!!).status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
        assertThat(contributionRepository.findByEventIdOrderByPayerMemberIdAsc(event.id!!)).isEmpty()
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                event.id!!, payer.id!!, NotificationType.FUNDRAISING_START, 0,
            ),
        ).isNull()

        // Прямой вызов internal-метода — результат SKIPPED_NO_TREASURER (без исключения)
        assertThat(eventService.startFundraisingInternal(event.id!!, ws.id!!))
            .isEqualTo(FundraisingStartResult.SKIPPED_NO_TREASURER)
        assertThat(reload(event.id!!).status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
    }

    // ------------------------------------------------------------------
    // Напоминания PAYMENT_REMINDER (§5 M5)
    // ------------------------------------------------------------------

    @Test
    fun `напоминания — FUNDRAISING+PENDING даёт PAYMENT_REMINDER remind_no=1, следующий день — remind_no=2, SENT — нет`() {
        val ws = createWorkspace()
        val treasurer = appointTreasurer(ws.id!!, "Treasurer Reminders")
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20) // days_until=5 ≥ 0
        val payer = createMember(ws.id!!, "Плательщик", month = 7, day = 1)
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.FUNDRAISING) // событие уже в сборе (без хук-перехода)
        paymentService.createContributionsForEvent(event) // взносы PENDING: treasurer + payer

        // День 1 (15 июня): remind_no = 1 + count(0) = 1
        setClockMoscow(LOCAL_TODAY, hour = 10)
        cron.run()
        assertThat(reminders(event.id!!, treasurer.id!!, remindNo = 1)).isNotNull()
        assertThat(reminders(event.id!!, payer.id!!, remindNo = 1)).isNotNull()
        assertThat(reminders(event.id!!, treasurer.id!!, remindNo = 2)).isNull()

        // Плательщик отметил перевод (PENDING → SENT) — напоминания останавливаются для него
        assertThat(paymentService.markSent(contributionFor(event.id!!, payer.id!!).paymentToken))
            .isEqualTo(MarkSentResult.MARKED)

        // День 2 (16 июня): treasurer (PENDING) → remind_no = 1 + 1 = 2; payer (SENT) — новых нет
        setClockMoscow(LOCAL_TODAY.plusDays(1), hour = 10)
        cron.run()
        assertThat(reminders(event.id!!, treasurer.id!!, remindNo = 2)).isNotNull()
        assertThat(reminders(event.id!!, payer.id!!, remindNo = 2)).isNull()
        // Имениннику напоминаний нет (взноса на него нет — anti-spoiler)
        assertThat(reminders(event.id!!, bday.id!!, remindNo = 1)).isNull()
    }

    @Test
    fun `напоминания — дедуп того же локального дня (дедуп-карта крона) — повторный прогон не дублирует`() {
        val ws = createWorkspace()
        val treasurer = appointTreasurer(ws.id!!, "Treasurer Dedup")
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20)
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.FUNDRAISING)
        paymentService.createContributionsForEvent(event)

        setClockMoscow(LOCAL_TODAY, hour = 10)
        cron.run()
        val outboxAfterFirst = notificationLogRepository.findAll()

        cron.run() // повторный прогон В ТОТ ЖЕ локальный день — дедуп (обработка пропускается)

        assertThat(notificationLogRepository.findAll()).hasSize(outboxAfterFirst.size)
        // ровно одна запись PAYMENT_REMINDER remind_no=1 на плательщика
        assertThat(reminders(event.id!!, treasurer.id!!, remindNo = 1)).isNotNull()
        assertThat(reminders(event.id!!, treasurer.id!!, remindNo = 2)).isNull()
    }

    @Test
    fun `напоминания — COMPLETED и прошлое событие (days_until меньше 0) не напоминаются`() {
        val ws = createWorkspace()
        val treasurer = appointTreasurer(ws.id!!, "Treasurer Completed")
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20)
        val completed = createEvent(ws.id!!, bday.id!!, 2026)
        setEventStatus(completed.id!!, BirthdayEventStatus.COMPLETED)
        paymentService.createContributionsForEvent(completed)
        // Прошлое событие (ДР 2025-06-20 — days_until < 0)
        val past = createEvent(ws.id!!, bday.id!!, 2025)
        setEventStatus(past.id!!, BirthdayEventStatus.FUNDRAISING)
        paymentService.createContributionsForEvent(past)

        setClockMoscow(LOCAL_TODAY, hour = 10)
        cron.run()

        assertThat(reminders(completed.id!!, treasurer.id!!, remindNo = 1)).isNull() // COMPLETED — стоп
        assertThat(reminders(past.id!!, treasurer.id!!, remindNo = 1)).isNull() // прошлое — пропуск
    }

    @Test
    fun `напоминания — день перехода только FUNDRAISING_START без PAYMENT_REMINDER, следующий день — напоминание (MINOR-3)`() {
        val ws = createWorkspace()
        appointTreasurer(ws.id!!, "Treasurer Transition Day")
        val bday = createMember(ws.id!!, "Именинник", month = 6, day = 20) // days_until=5 ≤ 7
        val payer = createMember(ws.id!!, "Плательщик", month = 7, day = 1)
        val event = createEvent(ws.id!!, bday.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.WISH_REQUESTED)

        // День перехода: FUNDRAISING + FUNDRAISING_START (remind 0), но БЕЗ PAYMENT_REMINDER
        // (MINOR-3: событие перешло В ЭТОМ прогоне — «вы ещё не отметили перевод» был бы дублём)
        setClockMoscow(LOCAL_TODAY, hour = 10)
        cron.run()
        assertThat(reload(event.id!!).status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                event.id!!, payer.id!!, NotificationType.FUNDRAISING_START, 0,
            ),
        ).isNotNull()
        assertThat(reminders(event.id!!, payer.id!!, remindNo = 1)).isNull()

        // Следующий день: PAYMENT_REMINDER remind 1 появляется
        setClockMoscow(LOCAL_TODAY.plusDays(1), hour = 10)
        cron.run()
        assertThat(reminders(event.id!!, payer.id!!, remindNo = 1)).isNotNull()
    }

    // ------------------------------------------------------------------
    // Идемпотентность outbox (гонка двойного enqueue)
    // ------------------------------------------------------------------

    @Test
    fun `outbox-идемпотентность — двойной enqueue FUNDRAISING_START даёт одну запись (уникат)`() {
        val ws = createWorkspace()
        val treasurer = appointTreasurer(ws.id!!, "Treasurer Idempotent")
        val bday = createMember(ws.id!!, "Именинник")
        val event = createEvent(ws.id!!, bday.id!!, 2026)

        val first = dispatcher.enqueueFundraisingStart(event, treasurer)
        val second = dispatcher.enqueueFundraisingStart(event, treasurer) // гонка/повтор

        assertThat(first).isNotNull()
        assertThat(second).isNull() // no-op по уникату (event, member, FUNDRAISING_START, 0)
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                event.id!!, treasurer.id!!, NotificationType.FUNDRAISING_START, 0,
            ),
        ).isNotNull()
        assertThat(notificationLogRepository.findAll()).hasSize(1)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun reminders(eventId: Long, memberId: Long, remindNo: Int) =
        notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
            eventId, memberId, NotificationType.PAYMENT_REMINDER, remindNo,
        )

    private fun contributionFor(eventId: Long, payerId: Long) =
        contributionRepository.findByEventIdAndPayerMemberId(eventId, payerId)!!

    private fun setClockMoscow(localDate: LocalDate, hour: Int) {
        val zdt = localDate.atTime(hour, 0).atZone(ZoneId.of("Europe/Moscow"))
        clock.setTo(zdt.toInstant())
    }

    private fun createWorkspace(
        defaultAmount: Int = 500,
    ): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                this.defaultAmount = defaultAmount
                paymentMethodType = PaymentMethodType.PHONE_SBP
                paymentAccount = "+7 900 123-45-67"
                paymentBankName = "Банк команды"
                timezone = "Europe/Moscow"
            }
        )

    /**
     * Назначает treasurer'а workspace (M5, §4.4): member с ДР в декабре (вне окна вишлиста/сбора —
     * его автособытие остаётся UPCOMING и не мешает assertions) + `default_treasurer_member_id`.
     * Вызывать ДО создания целевых событий (createEventInternal берёт treasurer из defaults).
     */
    private fun appointTreasurer(workspaceId: Long, displayName: String): WorkspaceMember {
        val treasurer = createMember(workspaceId, displayName, month = 12, day = 20)
        val ws = workspaceRepository.findById(workspaceId).orElseThrow()
        ws.defaultTreasurerMemberId = treasurer.id
        workspaceRepository.saveAndFlush(ws)
        return treasurer
    }

    private fun createMember(workspaceId: Long, displayName: String, month: Int = 8, day: Int = 15): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.displayName = displayName
                birthDate = LocalDate.of(1990, month, day)
                role = WorkspaceMemberRole.MEMBER
                email = "member-$month$day-${UUID.randomUUID().toString().take(6)}@example.com"
            }
        )

    private fun createEvent(workspaceId: Long, memberId: Long, year: Int): BirthdayEvent =
        eventService.createEventInternal(workspaceId, memberId, year)

    private fun reload(eventId: Long): BirthdayEvent = birthdayEventRepository.findById(eventId).orElseThrow()

    private fun setEventStatus(
        eventId: Long,
        status: BirthdayEventStatus,
        wishType: WishType? = null,
        wishText: String? = null,
    ) {
        val managed = reload(eventId)
        managed.status = status
        managed.wishType = wishType
        managed.wishText = wishText
        birthdayEventRepository.saveAndFlush(managed)
    }

    companion object {
        val BASE_INSTANT: Instant = Instant.parse("2026-06-15T07:00:00Z") // 10:00 MSK
        val LOCAL_TODAY: LocalDate = LocalDate.of(2026, 6, 15)

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}