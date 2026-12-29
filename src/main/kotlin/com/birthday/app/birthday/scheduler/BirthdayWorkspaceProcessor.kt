package com.birthday.app.birthday.scheduler

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.BirthdayEventDuplicateException
import com.birthday.app.birthday.service.EventService
import com.birthday.app.birthday.service.FundraisingTrigger
import com.birthday.app.birthday.service.FundraisingTriggerResult
import com.birthday.app.notification.NotificationDispatcher
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Обработка одной команды кроном дней рождения (PLAN.md §5 M4–M5, §10) — **в транзакции**
 * (вызывается [BirthdayCron.run] как отдельный бин, чтобы `@Transactional`-прокси сработал).
 *
 * Четыре шага:
 * 1. **Автосоздание событий** — для каждого member'а вычисляется БЛИЖАЙШИЙ ДР (этот год, если
 *    `event_date` не в прошлом, иначе следующий год); если события на этот год нет — создаётся
 *    (UPCOMING) через [EventService.createEventInternal] (системный актор, без admin-контекста).
 * 2. **Оконные переходы** (`days_until = DAYS.between(localToday, event_date)`, §10 — окно вместо
 *    равенства, чтобы пропуск «того дня» при падении/деплое не ломал переход):
 *    - `days_until <= ask_wish_days_before` и UPCOMING → WISH_REQUESTED + enqueue WISH_REQUEST
 *      (ссылка вишлиста; канал по VK-правилу [NotificationDispatcher]);
 *    - `days_until <= start_fundraising_days_before` и WISH_REQUESTED/WISH_RECEIVED → FUNDRAISING
 *      (если WISH_REQUESTED — wish_type=MONEY, §13.2). **M5-хук** (§5 M5, §6 сценарий 3) +
 *      **M7.2** (§13.21): «переход + взносы + outbox» выполняются в переиспользуемом
 *      [FundraisingTrigger.tryStartForEvent] (тот же метод вызывают EventService.saveWish /
 *      assignTreasurer / updateEventSettings — событийный старт без ожидания крона; крон —
 *      страховка): после STARTED — создание взносов ([PaymentService.createContributionsForEvent],
 *      идемпотентно) + enqueue FUNDRAISING_START каждому плательщику (remind_no=0). При
 *      SKIPPED_NO_TREASURER (нет treasurer'а, §4.4) — переход НЕ
 *      выполнен: skip + log.warn (НЕ исключение — не роняем обработку остальных событий/команд);
 *      админ назначает treasurer'а на странице события (предупреждение в UI).
 * 3. **Завершение прошедших событий (M6, §5/§13.2):** события с `event_date < localToday`
 *    (любой статус) → COMPLETED ([EventService.completeEventInternal]). Покрывает и события, не
 *    дошедшие до FUNDRAISING (например, без treasurer'а — §4.4): после даты событие закрывается,
 *    а не «висит» активным. COMPLETED видно имениннику (anti-spoiler: скрыты только активные —
 *    [com.birthday.app.birthday.service.EventSpoilerGuard]); напоминания для него прекращаются.
 *    Событие на следующий год создаёт шаг 1 (ближайший ДР: дата этого года прошла → следующий год).
 * 4. **Напоминания о сборах (M5, §5):** для событий в FUNDRAISING с `days_until >= 0` — плательщикам
 *    со статусом взноса PENDING enqueue PAYMENT_REMINDER с `remind_no = 1 + count(PAYMENT_REMINDER
 *    пары (event, member))`. Частота — ежедневно до event_date (команда обрабатывается один раз
 *    за локальный день — дедуп-карта [BirthdayCron]). Уникат outbox'а `(event, member, type,
 *    remind_no)` отсекает дубли ОДНОГО remind_no, но не дедуплицирует напоминания кросс-инстанс
 *    в пределах дня (второй инстанс инкрементит remind_no) — известный долг, MINOR-1 ревью M6a,
 *    примечания M6a PLAN.md. События, перешедшие в FUNDRAISING В ЭТОМ прогоне,
 *    из напоминаний ИСКЛЮЧЕНЫ (MINOR-3 ревью M5: в день перехода плательщик уже получил
 *    FUNDRAISING_START — «вы ещё не отметили перевод» был бы сбивающим дублем). Останов — взнос
 *    SENT/CONFIRMED или событие COMPLETED (завершающий шаг 3 выше). Решение задокументировано
 *    в примечаниях M5 PLAN.md.
 *
 * **Идемпотентность:** повторный прогон в тот же день / при сбое не даёт дублей — уникаты БД
 * `(member, event_date)` (события), `(event_id, payer_member_id)` (взносы, V6) и
 * `(event_id, member_id, type, remind_no)` (outbox) + переходы гейтятся текущим статусом
 * ([EventService] internal-методы бросают [com.birthday.app.birthday.service.InvalidEventTransitionException]
 * на недопустимом переходе, здесь он ловится и пропускается). Исключение — PAYMENT_REMINDER
 * кросс-инстанс в пределах одного дня (remind_no инкрементится; см. шаг 4 и примечания M6a
 * PLAN.md, MINOR-1 ревью M6a).
 *
 * Переходы внутри одного прогона взаимно исключены (`else if`): событие не «перепрыгивает» из
 * UPCOMING сразу в FUNDRAISING, минуя окно запроса вишлиста — сначала WISH_REQUESTED (именинник
 * может ответить), затем на следующем прогоне FUNDRAISING (если ответа не было → MONEY).
 */
@Service
class BirthdayWorkspaceProcessor(
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val birthdayEventRepository: BirthdayEventRepository,
    private val contributionRepository: ContributionRepository,
    private val notificationLogRepository: NotificationLogRepository,
    private val eventService: EventService,
    private val fundraisingTrigger: FundraisingTrigger,
    private val dispatcher: NotificationDispatcher,
) {

    private val log = LoggerFactory.getLogger(BirthdayWorkspaceProcessor::class.java)

    /**
     * Обрабатывает команду [workspace] на локальную дату [localToday]: автосоздание событий на
     * ближайший год + оконные переходы статусов + напоминания о сборах. Все изменения — в одной
     * транзакции.
     *
     * События, перешедшие в FUNDRAISING В ЭТОМ прогоне, исключаются из напоминаний
     * ([applyPaymentReminders]) — MINOR-3 ревью M5: в день перехода плательщик уже получает
     * FUNDRAISING_START (remind 0); PAYMENT_REMINDER «вы ещё не отметили перевод» в тот же день
     * — сбивающий дубль. Напоминания начинаются со следующего дня.
     *
     * @return счётчики прогона для [WorkspaceProcessResult] (кроном результат игнорируется;
     *         ручная синхронизация [WorkspaceSyncService] показывает их админу).
     */
    @Transactional
    fun processWorkspace(workspace: Workspace, localToday: LocalDate): WorkspaceProcessResult {
        val workspaceId = workspace.id ?: return WorkspaceProcessResult()
        val createdEvents = autoCreateEvents(workspace, localToday)
        val transitions = applyWindowTransitions(workspace, localToday)
        completePastEvents(workspace, localToday)
        applyPaymentReminders(workspace, localToday, transitions.startedFundraising)
        return WorkspaceProcessResult(
            createdEvents = createdEvents,
            fundraisingStarted = transitions.startedFundraising.size,
            skippedNoTreasurer = transitions.skippedNoTreasurer,
        )
    }

    /**
     * Шаг 1: автосоздание события на ближайший год для каждого member'а без события на этот год.
     *
     * @return количество событий, созданных В ЭТОМ прогоне (уже существовавшие не считаются).
     */
    private fun autoCreateEvents(workspace: Workspace, localToday: LocalDate): Int {
        val workspaceId = workspace.id!!
        var created = 0
        for (member in workspaceMemberRepository.findByWorkspaceId(workspaceId)) {
            val memberId = member.id!!
            // Ближайший ДР: этот год, если дата не в прошлом, иначе следующий (§10, примечание M4).
            val thisYearDate = eventService.computeEventDate(member.birthDate, localToday.year)
            val year = if (thisYearDate >= localToday) localToday.year else localToday.year + 1
            val targetDate = eventService.computeEventDate(member.birthDate, year)
            if (birthdayEventRepository.existsByBirthdayMemberIdAndEventDate(memberId, targetDate)) {
                continue // событие на этот год уже есть
            }
            try {
                eventService.createEventInternal(workspaceId, memberId, year)
                created++
            } catch (e: BirthdayEventDuplicateException) {
                // TOCTOU-гонка (уникат (member, event_date) V5) — событие уже создано; пропускаем.
                log.debug("Cron: событие для member={} на {} уже создано (гонка)", memberId, targetDate)
            }
        }
        return created
    }

    /** Итог шага 2: id событий, перешедших в FUNDRAISING в этом прогоне, + число skip'ов без treasurer'а. */
    private class WindowTransitions(
        val startedFundraising: Set<Long>,
        val skippedNoTreasurer: Int,
    )

    /** Исход перехода одного события в прогоне. */
    private enum class TransitionOutcome {
        /** Перешло в FUNDRAISING В ЭТОМ вызове. */
        STARTED,

        /** Перешло в WISH_REQUESTED (запрошен вишлист). */
        WISH_REQUESTED,

        /** Сбор не запущен: treasurer не назначен (событие остаётся в WISH_*). */
        SKIPPED_NO_TREASURER,

        /** Перехода не было (вне окна / статус не подходит / skip без treasurer-причины). */
        NOT_APPLIED,
    }

    /**
     * Шаг 2: оконные переходы статусов для всех не-COMPLETED событий с `days_until >= 0`.
     *
     * @return [WindowTransitions] — id событий, перешедших в FUNDRAISING В ЭТОМ прогоне
     *         (MINOR-3 ревью M5 — исключаются из напоминаний [applyPaymentReminders]),
     *         и число событий, для которых сбор не запущен из-за отсутствия treasurer'а.
     */
    private fun applyWindowTransitions(workspace: Workspace, localToday: LocalDate): WindowTransitions {
        val workspaceId = workspace.id!!
        val startedFundraising = mutableSetOf<Long>()
        var skippedNoTreasurer = 0
        for (event in birthdayEventRepository.findByWorkspaceId(workspaceId)) {
            if (event.status == BirthdayEventStatus.COMPLETED) continue
            val eventId = event.id ?: continue
            val daysUntil = ChronoUnit.DAYS.between(localToday, event.eventDate)
            if (daysUntil < 0) continue // день рождения уже прошёл — завершает completePastEvents (M6, шаг 3)
            try {
                when (applyTransitionForEvent(workspace, event, eventId, daysUntil)) {
                    TransitionOutcome.STARTED -> startedFundraising += eventId
                    TransitionOutcome.SKIPPED_NO_TREASURER -> skippedNoTreasurer++
                    else -> Unit
                }
            } catch (e: com.birthday.app.birthday.service.InvalidEventTransitionException) {
                // Статус сменился параллельно (или недопустимый переход) — пропускаем, следующий прогон сверит.
                log.debug("Cron: пропущен переход события {} (daysUntil={}): {}", eventId, daysUntil, e.message)
            }
        }
        return WindowTransitions(startedFundraising, skippedNoTreasurer)
    }

    /**
     * Переход одного события в окне.
     *
     * @return [TransitionOutcome] — STARTED (перешло в FUNDRAISING В ЭТОМ вызове; MINOR-3 —
     *         исключение из напоминаний этого прогона), SKIPPED_NO_TREASURER (сбор не запущен —
     *         treasurer не назначен) либо любой другой исход без перехода.
     */
    private fun applyTransitionForEvent(
        workspace: Workspace,
        event: BirthdayEvent,
        eventId: Long,
        daysUntil: Long,
    ): TransitionOutcome {
        val workspaceId = workspace.id!!
        // Взаимно исключающие переходы (else if): один переход на событие за прогон (см. KDoc класса).
        if (daysUntil <= workspace.askWishDaysBefore && event.status == BirthdayEventStatus.UPCOMING) {
            val updated = eventService.markWishRequestedInternal(eventId, workspaceId)
            val birthdayMemberId = event.birthdayMemberId
            val member = birthdayMemberId?.let { workspaceMemberRepository.findByWorkspaceIdAndId(workspaceId, it) }
            if (member != null) {
                // Outbox в той же транзакции (§4.6): WISH_REQUEST + ссылка вишлиста; канал по VK-правилу.
                dispatcher.enqueueWishRequest(updated, member)
            } else {
                log.warn("Cron: именинник member={} события {} не найден — WISH_REQUEST не поставлен", birthdayMemberId, eventId)
            }
            return TransitionOutcome.WISH_REQUESTED
        } else if (daysUntil <= workspace.startFundraisingDaysBefore &&
            (event.status == BirthdayEventStatus.WISH_REQUESTED || event.status == BirthdayEventStatus.WISH_RECEIVED)
        ) {
            // ------------------------------------------------------------------
            // M5-ХУК (§5 M5, §6 сценарий 3) + M7.2 (§13.21): «переход + взносы + outbox» —
            // в переиспользуемом [FundraisingTrigger.tryStartForEvent] (тот же метод вызывают
            // EventService.saveWish / assignTreasurer / updateEventSettings — событийный старт
            // без ожидания крона; крон остаётся страховкой). При [FundraisingTriggerResult
            // .SKIPPED_NO_TREASURER] (§4.4) переход НЕ выполнен — skip + log.warn (НЕ исключение:
            // не роняем обработку остальных событий/команд); админ назначает treasurer'а на
            // странице события (предупреждение в UI списка/деталей). Событие остаётся в WISH_*.
            // ------------------------------------------------------------------
            val result = fundraisingTrigger.tryStartForEvent(event, workspace)
            if (result == FundraisingTriggerResult.STARTED) {
                return TransitionOutcome.STARTED // перешло в FUNDRAISING этим прогоном — напоминания пропускаются (MINOR-3)
            }
            if (result == FundraisingTriggerResult.SKIPPED_NO_TREASURER) {
                log.warn(
                    "Cron: событие {} — сбор не запущен: treasurer не назначен " +
                        "(назначьте ответственного за сбор на странице события)",
                    eventId,
                )
                return TransitionOutcome.SKIPPED_NO_TREASURER
            }
            return TransitionOutcome.NOT_APPLIED
        }
        return TransitionOutcome.NOT_APPLIED
    }

    /**
     * Шаг 3 (M6, §5/§13.2): завершение прошедших событий. Все события с `event_date < localToday`
     * в любом статусе, кроме COMPLETED, переводятся в COMPLETED
     * ([EventService.completeEventInternal] — идемпотентен, допустим из любого статуса): событие,
     * не дошедшее до FUNDRAISING (например, без treasurer'а — §4.4), после даты закрывается, а не
     * «висит» активным. COMPLETED-событие видно имениннику (anti-spoiler: скрыты только активные —
     * [com.birthday.app.birthday.service.EventSpoilerGuard]); напоминания о сборах для него
     * прекращаются (гейт статуса в [applyPaymentReminders]). Событие на следующий год уже создано
     * шагом 1 ([autoCreateEvents]: ближайший ДР — если дата этого года прошла, следующий год).
     */
    private fun completePastEvents(workspace: Workspace, localToday: LocalDate) {
        val workspaceId = workspace.id!!
        for (event in birthdayEventRepository.findByWorkspaceId(workspaceId)) {
            if (event.status == BirthdayEventStatus.COMPLETED) continue
            val eventId = event.id ?: continue
            if (event.eventDate.isBefore(localToday)) {
                eventService.completeEventInternal(eventId, workspaceId)
            }
        }
    }

    /**
     * Шаг 4 (M5, §5): напоминания о неоплаченных взносах. Для каждого события в FUNDRAISING с
     * `days_until >= 0` (event_date ещё не наступил; COMPLETED отсеивается статусом) — плательщикам
     * со статусом взноса PENDING enqueue PAYMENT_REMINDER:
     * `remind_no = 1 + count(PAYMENT_REMINDER пары (event, member))` — серия напоминаний через
     * разные remind_no не блокируется уникатом outbox'а; дедуп «того же локального дня» — дедуп-карта
     * [BirthdayCron] (команда обрабатывается один раз за день) + уникат `(event, member, type, remind_no)`.
     * **Ограничение униката (MINOR-1 ревью M6a):** он отсекает дубли ОДНОГО remind_no (TOCTOU-гонка,
     * повторный enqueue), но НЕ дедуплицирует PAYMENT_REMINDER кросс-инстанс в пределах дня — второй
     * инстанс, выигравший лок позже, инкрементит remind_no и ставит дубль (долг single-instance MVP,
     * примечания M6a PLAN.md).
     * Останов: взнос SENT/CONFIRMED (не PENDING — не попадает в выборку) или событие COMPLETED.
     * Частота — ежедневно до event_date (решение задокументировано в примечаниях M5 PLAN.md).
     *
     * **MINOR-3 ревью M5:** события из [startedToday] (перешедшие в FUNDRAISING В ЭТОМ прогоне)
     * пропускаются — плательщик уже получил FUNDRAISING_START (remind 0) в этой же транзакции;
     * PAYMENT_REMINDER «вы ещё не отметили перевод» в день перехода — сбивающий дубль.
     * Напоминания начинаются со следующего локального дня.
     */
    private fun applyPaymentReminders(workspace: Workspace, localToday: LocalDate, startedToday: Set<Long>) {
        val workspaceId = workspace.id!!
        for (event in birthdayEventRepository.findByWorkspaceId(workspaceId)) {
            if (event.status != BirthdayEventStatus.FUNDRAISING) continue
            val eventId = event.id ?: continue
            if (eventId in startedToday) continue // переход этим прогоном — FUNDRAISING_START уже поставлен (MINOR-3)
            val daysUntil = ChronoUnit.DAYS.between(localToday, event.eventDate)
            if (daysUntil < 0) continue // ДР уже прошёл — событие завершает completePastEvents (M6, шаг 3)
            for (contribution in contributionRepository.findByEventIdAndStatus(eventId, PaymentStatus.PENDING)) {
                val payer = workspaceMemberRepository.findByWorkspaceIdAndId(workspaceId, contribution.payerMemberId!!)
                if (payer == null) continue // defensive: каскады V6/V3 не должны допускать
                val remindNo = 1 + notificationLogRepository.countByEventIdAndMemberIdAndType(
                    eventId, payer.id!!, NotificationType.PAYMENT_REMINDER,
                ).toInt()
                dispatcher.enqueuePaymentReminder(event, payer, remindNo)
            }
        }
    }
}
