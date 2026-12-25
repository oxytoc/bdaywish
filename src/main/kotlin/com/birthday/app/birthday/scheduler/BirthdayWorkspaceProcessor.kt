package com.birthday.app.birthday.scheduler

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.BirthdayEventDuplicateException
import com.birthday.app.birthday.service.EventService
import com.birthday.app.notification.NotificationDispatcher
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Обработка одной команды кроном дней рождения (PLAN.md §5 M4, §10) — **в транзакции**
 * (вызывается [BirthdayCron.run] как отдельный бин, чтобы `@Transactional`-прокси сработал).
 *
 * Два шага:
 * 1. **Автосоздание событий** — для каждого member'а вычисляется БЛИЖАЙШИЙ ДР (этот год, если
 *    `event_date` не в прошлом, иначе следующий год); если события на этот год нет — создаётся
 *    (UPCOMING) через [EventService.createEventInternal] (системный актор, без admin-контекста).
 * 2. **Оконные переходы** (`days_until = DAYS.between(localToday, event_date)`, §10 — окно вместо
 *    равенства, чтобы пропуск «того дня» при падении/деплое не ломал переход):
 *    - `days_until <= ask_wish_days_before` и UPCOMING → WISH_REQUESTED + enqueue WISH_REQUEST
 *      (ссылка вишлиста; канал по VK-правилу [NotificationDispatcher]);
 *    - `days_until <= start_fundraising_days_before` и WISH_REQUESTED/WISH_RECEIVED → FUNDRAISING
 *      (если WISH_REQUESTED — wish_type=MONEY, §13.2). Contributions + уведомление о сборе — **M5**.
 *
 * **Идемпотентность:** повторный прогон в тот же день / при сбое не даёт дублей — уникаты БД
 * `(member, event_date)` (события) и `(event_id, member_id, type, remind_no)` (outbox) + переходы
 * гейтятся текущим статусом ([EventService] internal-методы бросают [com.birthday.app.birthday.service.InvalidEventTransitionException]
 * на недопустимом переходе, здесь он ловится и пропускается).
 *
 * Переходы внутри одного прогона взаимно исключены (`else if`): событие не «перепрыгивает» из
 * UPCOMING сразу в FUNDRAISING, минуя окно запроса вишлиста — сначала WISH_REQUESTED (именинник
 * может ответить), затем на следующем прогоне FUNDRAISING (если ответа не было → MONEY).
 */
@Service
class BirthdayWorkspaceProcessor(
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val birthdayEventRepository: BirthdayEventRepository,
    private val eventService: EventService,
    private val dispatcher: NotificationDispatcher,
) {

    private val log = LoggerFactory.getLogger(BirthdayWorkspaceProcessor::class.java)

    /**
     * Обрабатывает команду [workspace] на локальную дату [localToday]: автосоздание событий на
     * ближайший год + оконные переходы статусов. Все изменения — в одной транзакции.
     */
    @Transactional
    fun processWorkspace(workspace: Workspace, localToday: LocalDate) {
        val workspaceId = workspace.id ?: return
        autoCreateEvents(workspace, localToday)
        applyWindowTransitions(workspace, localToday)
    }

    /** Шаг 1: автосоздание события на ближайший год для каждого member'а без события на этот год. */
    private fun autoCreateEvents(workspace: Workspace, localToday: LocalDate) {
        val workspaceId = workspace.id!!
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
            } catch (e: BirthdayEventDuplicateException) {
                // TOCTOU-гонка (уникат (member, event_date) V5) — событие уже создано; пропускаем.
                log.debug("Cron: событие для member={} на {} уже создано (гонка)", memberId, targetDate)
            }
        }
    }

    /** Шаг 2: оконные переходы статусов для всех не-COMPLETED событий с `days_until >= 0`. */
    private fun applyWindowTransitions(workspace: Workspace, localToday: LocalDate) {
        val workspaceId = workspace.id!!
        for (event in birthdayEventRepository.findByWorkspaceId(workspaceId)) {
            if (event.status == BirthdayEventStatus.COMPLETED) continue
            val eventId = event.id ?: continue
            val daysUntil = ChronoUnit.DAYS.between(localToday, event.eventDate)
            if (daysUntil < 0) continue // день рождения уже прошёл — COMPLETED/очистка это M6 (§5)
            try {
                applyTransitionForEvent(workspace, event, eventId, daysUntil)
            } catch (e: com.birthday.app.birthday.service.InvalidEventTransitionException) {
                // Статус сменился параллельно (или недопустимый переход) — пропускаем, следующий прогон сверит.
                log.debug("Cron: пропущен переход события {} (daysUntil={}): {}", eventId, daysUntil, e.message)
            }
        }
    }

    private fun applyTransitionForEvent(workspace: Workspace, event: BirthdayEvent, eventId: Long, daysUntil: Long) {
        val workspaceId = workspace.id!!
        // Взаимно исключающие переходы (else if): один переход на событие за прогон (см. KDoc класса).
        if (daysUntil <= workspace.askWishDaysBefore && event.status == BirthdayEventStatus.UPCOMING) {
            val updated = eventService.markWishRequestedInternal(eventId, workspaceId)
            val birthdayMemberId = event.birthdayMemberId ?: return
            val member = workspaceMemberRepository.findByWorkspaceIdAndId(workspaceId, birthdayMemberId)
            if (member != null) {
                // Outbox в той же транзакции (§4.6): WISH_REQUEST + ссылка вишлиста; канал по VK-правилу.
                dispatcher.enqueueWishRequest(updated, member)
            } else {
                log.warn("Cron: именинник member={} события {} не найден — WISH_REQUEST не поставлен", birthdayMemberId, eventId)
            }
        } else if (daysUntil <= workspace.startFundraisingDaysBefore &&
            (event.status == BirthdayEventStatus.WISH_REQUESTED || event.status == BirthdayEventStatus.WISH_RECEIVED)
        ) {
            eventService.startFundraisingInternal(eventId, workspaceId)
            // ------------------------------------------------------------------
            // M5-ХУК (§5 M5, §6 сценарий 3): здесь подключаются
            //  - создание contributions для всех кроме именинника (default_amount / кастом события,
            //    payment_token на взнос, treasurer_member_id);
            //  - enqueue уведомления FUNDRAISING_START (сумма, реквизиты treasurer'а, /pay/{token}).
            // В M4 — только статусный переход (WISH_REQUESTED → FUNDRAISING + MONEY при отсутствии ответа).
            // ------------------------------------------------------------------
        }
    }
}
