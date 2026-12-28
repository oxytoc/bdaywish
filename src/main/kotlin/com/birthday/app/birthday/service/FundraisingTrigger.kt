package com.birthday.app.birthday.service

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.notification.NotificationDispatcher
import com.birthday.app.payment.service.PaymentService
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * Событийный запуск сбора (PLAN.md §5 M7.2, решение §13.21): «переход WISH_* → FUNDRAISING +
 * взносы + outbox» — переиспользуемый метод, общий для
 * - крона ([com.birthday.app.birthday.scheduler.BirthdayWorkspaceProcessor] — страховка);
 * - [EventService.saveWish] (именинник ответил на вишлист-запрос);
 * - [EventService.assignTreasurer] / [EventService.updateEventSettings] (админ назначил treasurer'а).
 *
 * Условия запуска (все три — иначе no-op, событие дождётся крона):
 * 1. **Окно сбора** — `daysUntil <= workspace.start_fundraising_days_before`, где
 *    `daysUntil = DAYS.between(localToday, event_date)`, `localToday` — локальная дата
 *    **в TZ команды** (та же формула, что у крона, §13.5 per-workspace TZ; событие с уже
 *    прошедшим `event_date` не стартует — его завершает cron, M6);
 * 2. **Статус** `WISH_REQUESTED` или `WISH_RECEIVED`;
 * 3. **treasurer назначен** (`treasurer_member_id != null`, §4.4).
 *
 * При выполнении → [EventService.startFundraisingInternal] (гейт статусов + §4.4 — повторный
 * источник истины) + [PaymentService.createContributionsForEvent] (идемпотентно, уникат V6
 * `(event_id, payer_member_id)`) + [NotificationDispatcher.enqueueFundraisingStart] каждому
 * плательщику (remind_no=0; уникат outbox'а V7 `(event_id, member_id, type, remind_no)`).
 *
 * **Транзакционность и гонки:** [Transactional] (REQUIRED) — при вызове из @Transactional-методов
 * EventService (saveWish/assignTreasurer/updateEventSettings) присоединяется к их транзакции:
 * переход + взносы + outbox — атомарно (outbox-паттерн §4.6). При самостоятельном вызове
 * (крон) выполняется в транзакции крона. Перед гейтами событие перечитывается с
 * `SELECT ... FOR UPDATE`, поэтому параллельная смена статуса сериализуется с запуском сбора.
 *
 * **Идемпотентность:** повторный вызов при статусе уже FUNDRAISING — no-op
 * ([FundraisingTriggerResult.SKIPPED_WRONG_STATUS]); дубли взносов/outbox отсекаются
 * уникатами БД (V6/V7) и prelim-проверками PaymentService/NotificationOutboxService.
 */
@Service
class FundraisingTrigger(
    private val birthdayEventRepository: BirthdayEventRepository,
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val eventService: EventService,
    private val paymentService: PaymentService,
    private val dispatcher: NotificationDispatcher,
    private val clock: Clock,
) {

    private val log = LoggerFactory.getLogger(FundraisingTrigger::class.java)

    /**
     * Пытается запустить сбор по событию [event] в команде [workspace].
     *
     * Перед проверкой гейтов метод перечитывает событие с блокировкой строки `FOR UPDATE`:
     * это сериализует конкурентные переходы одного события и исключает ситуацию, когда
     * [EventService.startFundraisingInternal] обнаружит уже закоммиченную смену статуса.
     * Невалидный статус, отсутствующее событие и не выполненные условия запуска возвращаются
     * как skip без исключения. Технические ошибки БД при атомарном запуске намеренно не
     * проглатываются: вызывающая транзакция должна откатиться целиком.
     *
     * @return [FundraisingTriggerResult.STARTED] — переход выполнен В ЭТОМ вызове (взносы +
     *         outbox созданы); иначе — причина skip'а (событие остаётся в WISH_* и дождётся
     *         крона / назначения treasurer'а).
     */
    @Transactional
    fun tryStartForEvent(event: BirthdayEvent, workspace: Workspace): FundraisingTriggerResult {
        val workspaceId = workspace.id ?: return FundraisingTriggerResult.SKIPPED_NOT_PERSISTED
        val eventId = event.id ?: return FundraisingTriggerResult.SKIPPED_NOT_PERSISTED
        val lockedEvent = birthdayEventRepository.findByWorkspaceIdAndIdForUpdate(workspaceId, eventId)
            ?: return FundraisingTriggerResult.SKIPPED_NOT_PERSISTED
        if (lockedEvent.status != BirthdayEventStatus.WISH_REQUESTED &&
            lockedEvent.status != BirthdayEventStatus.WISH_RECEIVED
        ) {
            return FundraisingTriggerResult.SKIPPED_WRONG_STATUS
        }
        // Окно сбора — в TZ команды (формула крона, §10/§13.5): daysUntil = DAYS.between(localToday, event_date).
        val localToday = try {
            ZonedDateTime.ofInstant(clock.instant(), ZoneId.of(workspace.timezone)).toLocalDate()
        } catch (e: Exception) {
            log.warn("Trigger: невалидная timezone '{}' команды {} — событийный старт сбора пропущен",
                workspace.timezone, workspaceId)
            return FundraisingTriggerResult.SKIPPED_NOT_IN_WINDOW
        }
        val daysUntil = ChronoUnit.DAYS.between(localToday, lockedEvent.eventDate)
        if (daysUntil > workspace.startFundraisingDaysBefore) {
            return FundraisingTriggerResult.SKIPPED_NOT_IN_WINDOW // окно ещё не наступило — дождётся крона
        }
        if (daysUntil < 0) {
            // ДР уже прошёл — сбор не стартуем; прошедшие события завершает cron (completePastEvents, M6).
            return FundraisingTriggerResult.SKIPPED_NOT_IN_WINDOW
        }
        if (lockedEvent.treasurerMemberId == null) {
            // §4.4: FUNDRAISING без treasurer'а не запускается — событие ждёт назначения.
            return FundraisingTriggerResult.SKIPPED_NO_TREASURER
        }
        val result = eventService.startFundraisingInternal(eventId, workspaceId)
        if (result == FundraisingStartResult.SKIPPED_NO_TREASURER) {
            // Defensive: treasurer'а нет (гейт §4.4 внутри startFundraisingInternal) — skip, не исключение.
            return FundraisingTriggerResult.SKIPPED_NO_TREASURER
        }
        // ------------------------------------------------------------------
        // M5-ХУК (§5 M5, §6 сценарий 3): переход выполнен — взносы для всех
        // кроме именинника (идемпотентно, уникат V6) + FUNDRAISING_START каждому
        // плательщику (remind_no=0, канал по VK-правилу). Взносы + статус + outbox —
        // в одной транзакции (REQUIRED: присоединяемся к транзакции вызывающего).
        // ------------------------------------------------------------------
        val updated = birthdayEventRepository.findByWorkspaceIdAndId(workspaceId, eventId)
            ?: run {
                log.warn("Trigger: событие {} пропало после перехода в FUNDRAISING — взносы не созданы", eventId)
                return FundraisingTriggerResult.SKIPPED_NOT_PERSISTED
            }
        val contributions = paymentService.createContributionsForEvent(updated)
        for (contribution in contributions) {
            val payer = workspaceMemberRepository.findByWorkspaceIdAndId(
                workspaceId, contribution.payerMemberId!!,
            )
            if (payer == null) {
                log.warn("Trigger: плательщик member={} события {} не найден — FUNDRAISING_START не поставлен",
                    contribution.payerMemberId, eventId)
                continue
            }
            dispatcher.enqueueFundraisingStart(updated, payer, remindNo = 0)
        }
        return FundraisingTriggerResult.STARTED
    }
}
