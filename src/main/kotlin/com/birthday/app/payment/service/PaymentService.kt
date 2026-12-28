package com.birthday.app.payment.service

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventSpoilerGuard
import com.birthday.app.notification.NotificationDispatcher
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.payment.dto.CollectionRow
import com.birthday.app.payment.dto.MyContributionRow
import com.birthday.app.payment.dto.PayPageData
import com.birthday.app.payment.model.Contribution
import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.tenant.service.WorkspaceService
import org.slf4j.LoggerFactory
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

/**
 * Сборы (contributions) — PLAN.md §5 M5, §4.5, §6 сценарий 3, решения §13.7/§13.10/§13.11.
 *
 * Мультитенантность и изоляция (правило 1 AGENTS.md, RLS НЕ используем): операции таблицы сбора
 * идут через проверку членства/роли в [WorkspaceService] и через событие (`event → workspace`);
 * чужой workspace → [AccessDeniedException] → 403 (паттерн [com.birthday.app.birthday.service.EventService]).
 * Публичный `/pay/{token}` — БЕЗ логина: единственная «глобальная» выборка по `payment_token`
 * (паттерн magic_token/invite_token); страница раскрывает только ДАННЫЕ ЭТОГО плательщика
 * ([com.birthday.app.payment.dto.PayPageData]).
 *
 * **Создание взносов** ([createContributionsForEvent]) — хук крона при переходе события в
 * FUNDRAISING: для всех членов команды КРОМЕ именинника, сумма = `workspaces.default_amount`,
 * payment_token ≥128 бит (SecureRandom 16 байт → Base64-url, retry + UNIQUE БД — паттерн
 * magic_token). Идемпотентно: уникат `(event_id, payer_member_id)` V6 → повторный запуск не
 * дублирует. Работает В ТРАНЗАКЦИИ ВЫЗЫВАЮЩЕГО КОДА (REQUIRED): взносы + статус события +
 * outbox FUNDRAISING_START атомарны (§4.6).
 *
 * **«Я перевёл»** ([markSent]): условный UPDATE PENDING → SENT (`WHERE status = 'PENDING'`) —
 * гонка параллельных POST'ов разрешается атомарно; повтор на SENT — no-op; CONFIRMED через
 * `/pay` НЕ отменяется (§13.10 — токен одноразовый).
 *
 * **Подтверждение и сумма** (§13.7, §13.11): подтверждает/редактирует сумму только **ADMIN
 * workspace** или **treasurer ЭТОГО события** (роль ADMIN = роль в конкретном workspace —
 * «ADMIN команды», не системная); MEMBER и treasurer ДРУГОГО события → 403. Audit — поля
 * `sent_at`/`confirmed_at`/`confirmed_by_member_id`/`updated_at` прямо во взносе.
 *
 * **Anti-spoiler путь (b)** (§7, MINOR-1 ревью M5): залогиненный именинник НЕ видит статусы
 * взносов своего активного события — list/confirm/amount → 403 ([EventSpoilerGuard], тот же
 * предикат, что в EventService), даже если он ADMIN workspace; COMPLETED — видно.
 *
 * **Гонки мутаций менеджеров** (MINOR-2 ревью M5): confirm и смена суммы — ТОЧЕЧНЫЕ conditional
 * UPDATE ([ContributionRepository.confirmIfSent] / [ContributionRepository.updateAmount] по
 * образцу [ContributionRepository.markSentIfPending]), а не запись всей строки из устаревшего
 * чтения Hibernate — параллельная правка суммы не откатывается подтверждением.
 *
 * **M7.5 (§0.2 п.6, §5 M7.5) — видимость взносов плательщику + уведомление treasurer'а:**
 * - [markSent] при успешном переходе PENDING → SENT ставит в outbox (В ТОЙ ЖЕ транзакции)
 *   `TRANSFER_SENT` treasurer'у события (ключ идемпотентности —
 *   `(event, treasurer, TRANSFER_SENT, remind_no = contribution_id)`, см. KDoc
 *   [NotificationDispatcher.enqueueTransferSent]); treasurer не назначен / не найден —
 *   enqueue пропускается, markSent НЕ падает;
 * - [listMyContributions] — блок «Мои взносы» дашборда (взносы плательщика по ВСЕМ его
 *   командам, событие не COMPLETED);
 * - [getMyEventContribution] — карточка «Ваш взнос» на детали события (только плательщику);
 * - [remindPayer] — внеочередной `PAYMENT_REMINDER` из таблицы сбора (кнопка «Напомнить»,
 *   серия remind_no — та же формула, что у крона).
 */
@Service
class PaymentService(
    private val contributionRepository: ContributionRepository,
    private val birthdayEventRepository: BirthdayEventRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val workspaceService: WorkspaceService,
    private val detailsResolver: PaymentDetailsResolver,
    private val dispatcher: NotificationDispatcher,
    private val notificationLogRepository: NotificationLogRepository,
) {

    private val log = LoggerFactory.getLogger(PaymentService::class.java)

    /**
     * Создаёт взносы события для всех членов workspace КРОМЕ именинника (§6 сценарий 3).
     * Сумма = `workspaces.default_amount`; payment_token генерируется на каждый взнос
     * (≥128 бит, retry + UNIQUE). Идемпотентно: член с уже существующим взносом пропускается
     * (уникат `uq_contributions_event_payer`, V6) — повторный запуск крона не дублирует.
     *
     * Работает в транзакции вызывающего кода (крон: переход статуса + взносы + outbox — атомарно).
     *
     * @return ВСЕ взносы события (существующие + созданные) — для enqueue FUNDRAISING_START
     *         каждому плательщику; идемпотентность доставки обеспечивает outbox-уникат.
     */
    @Transactional
    fun createContributionsForEvent(event: BirthdayEvent): List<Contribution> {
        val workspaceId = event.workspaceId
            ?: throw IllegalStateException("Событие без workspace_id — взносы невозможны")
        val eventId = event.id
            ?: throw IllegalStateException("Событие без id — взносы невозможны")
        val workspace = workspaceRepository.findById(workspaceId)
            .orElseThrow { IllegalStateException("Workspace $workspaceId не найден для создания взносов") }
        val amount = workspace.defaultAmount

        for (member in workspaceMemberRepository.findByWorkspaceId(workspaceId)) {
            val memberId = member.id ?: continue
            if (memberId == event.birthdayMemberId) continue // именинник не сдаёт (anti-spoiler, §7)
            if (contributionRepository.existsByEventIdAndPayerMemberId(eventId, memberId)) continue // идемпотентность
            contributionRepository.save(
                Contribution().apply {
                    this.eventId = eventId
                    this.payerMemberId = memberId
                    this.amount = amount
                    paymentToken = generateUniquePaymentToken()
                    status = PaymentStatus.PENDING
                }
            )
        }
        return contributionRepository.findByEventIdOrderByPayerMemberIdAsc(eventId)
    }

    /**
     * Данные публичной страницы `/pay/{token}` (GET, без логина). Только данные ЭТОГО плательщика
     * + эффективные реквизиты (override сбора, иначе workspace — [PaymentDetailsResolver]).
     *
     * @throws InvalidPayTokenException токен не найден (единое сообщение — без уточнений, §7).
     */
    fun getPayPageData(paymentToken: String): PayPageData {
        val contribution = contributionRepository.findByPaymentToken(paymentToken)
            ?: throw InvalidPayTokenException()
        val event = birthdayEventRepository.findById(contribution.eventId!!)
            // Defensive: FK ON DELETE CASCADE (V6) гарантирует существование события.
            .orElseThrow { InvalidPayTokenException() }
        val birthdayMemberName = resolveMemberName(event.workspaceId, event.birthdayMemberId)
        val workspace = event.workspaceId?.let { wsId -> workspaceRepository.findById(wsId).orElse(null) }
        val details = detailsResolver.resolve(event, workspace)
        return PayPageData(
            birthdayMemberName = birthdayMemberName,
            eventDate = event.eventDate,
            amount = contribution.amount,
            method = details.method,
            account = details.account,
            bank = details.bank,
            status = contribution.status,
            canMarkSent = contribution.status == PaymentStatus.PENDING,
        )
    }

    /**
     * Публичный «Я перевёл» (POST `/pay/{token}`, без логина): PENDING → SENT + `sent_at` через
     * условный UPDATE ([ContributionRepository.markSentIfPending]) — атомарно от гонок параллельных
     * POST'ов. Повторный POST на SENT — идемпотентный no-op БЕЗ изменения `sent_at`;
     * CONFIRMED — «уже подтверждено» (treasurer не отменяет подтверждение через `/pay`, §13.10).
     *
     * **M7.5 (§0.2 п.6):** при успешном переходе В ТОЙ ЖЕ транзакции ставится outbox-запись
     * `TRANSFER_SENT` treasurer'у события («отметил перевод — подтвердите»); ключ
     * идемпотентности `(event, treasurer, TRANSFER_SENT, remind_no = contribution_id)` —
     * повторный markSent дедуплицируется уникатом V7 (и доenqueue-дедупа не доходит: переход
     * одноразовый). Treasurer не назначен / member-запись не найдена — enqueue пропускается.
     *
     * @throws InvalidPayTokenException токен не найден.
     */
    @Transactional
    fun markSent(paymentToken: String): MarkSentResult {
        val updated = contributionRepository.markSentIfPending(paymentToken, Instant.now())
        if (updated == 1) {
            // M7.5: уведомление treasurer'у об отметке перевода — outbox-паттерн §4.6
            // (PENDING-запись в той же транзакции, что и бизнес-переход). Перечитываем взнос
            // (native UPDATE не синхронизирует persistence context; в этой транзакции сущность
            // ранее не загружалась → SELECT видит актуальную строку).
            val contribution = contributionRepository.findByPaymentToken(paymentToken)
            if (contribution != null) {
                enqueueTransferSentToTreasurer(contribution)
            }
            return MarkSentResult.MARKED
        }
        val contribution = contributionRepository.findByPaymentToken(paymentToken)
            ?: throw InvalidPayTokenException()
        // 0 строк — статус на момент UPDATE уже не PENDING: SENT (идемпотентный повтор/гонка)
        // или CONFIRMED. Ветку PENDING здесь быть не может (переход либо выполнен, либо строка
        // уже не PENDING); defensive-ветка → ALREADY_SENT.
        return if (contribution.status == PaymentStatus.CONFIRMED) {
            MarkSentResult.ALREADY_CONFIRMED
        } else {
            MarkSentResult.ALREADY_SENT
        }
    }

    /**
     * M7.5 (§0.2 п.6): `TRANSFER_SENT` treasurer'у об отметке перевода плательщиком — В ТОЙ ЖЕ
     * транзакции, что и переход PENDING → SENT ([markSent]). Пропускает enqueue без падения,
     * если treasurer не назначен (`treasurer_member_id` null — взносы при этом теоретически
     * могли создаться до назначения/отмены) или его member-запись не найдена (defensive:
     * каскады V6 не допускают сирот, но markSent публичный и не должен падать из-за данных).
     */
    private fun enqueueTransferSentToTreasurer(contribution: Contribution) {
        val event = birthdayEventRepository.findById(contribution.eventId!!).orElse(null)
            ?: return // defensive: FK ON DELETE CASCADE (V6)
        val treasurerMemberId = event.treasurerMemberId
        if (treasurerMemberId == null) {
            log.warn("markSent: событие {} без treasurer'а — TRANSFER_SENT не поставлен", event.id)
            return
        }
        val treasurer = event.workspaceId?.let { wsId ->
            workspaceMemberRepository.findByWorkspaceIdAndId(wsId, treasurerMemberId)
        }
        if (treasurer == null) {
            log.warn(
                "markSent: treasurer member={} события {} не найден — TRANSFER_SENT не поставлен",
                treasurerMemberId, event.id,
            )
            return
        }
        dispatcher.enqueueTransferSent(event, treasurer, contribution)
    }

    /**
     * Таблица сбора (GET .../collections): доступ — treasurer ЭТОГО события или ADMIN workspace
     * (MEMBER → 403; чужой workspace → 403); именинник своего АКТИВНОГО события → 403
     * (anti-spoiler (b), [EventSpoilerGuard] — MINOR-1 ревью M5; COMPLETED — видно).
     * Порядок строк — по `payer_member_id`.
     *
     * @throws AccessDeniedException нет прав (не member / не ADMIN и не treasurer этого сбора /
     *         именинник своего активного события).
     */
    fun listCollections(workspaceId: Long, eventId: Long, actingUserId: Long): List<CollectionRow> {
        val (_, _) = requireCollectionManager(workspaceId, eventId, actingUserId)
        val names = workspaceMemberRepository.findByWorkspaceId(workspaceId)
            .associate { it.id!! to it.displayName }
        return contributionRepository.findByEventIdOrderByPayerMemberIdAsc(eventId).map { contribution ->
            CollectionRow(
                contributionId = contribution.id!!,
                payerName = names[contribution.payerMemberId] ?: FALLBACK_MEMBER_NAME,
                amount = contribution.amount,
                status = contribution.status,
                sentAt = contribution.sentAt,
                confirmedAt = contribution.confirmedAt,
                confirmedByName = contribution.confirmedByMemberId?.let { names[it] },
                sentAtText = contribution.sentAt?.let(::formatInstant),
                confirmedAtText = contribution.confirmedAt?.let(::formatInstant),
            )
        }
    }

    /**
     * Подтверждение взноса treasurer'ом / ADMIN'ом команды (POST .../collections/{id}/confirm):
     * SENT → CONFIRMED + `confirmed_at` + `confirmed_by_member_id` (§4.5, §13.11).
     * CONFIRMED — повторный confirm: no-op с сообщением ([ConfirmResult.ALREADY_CONFIRMED]);
     * PENDING — подтверждать нечего ([ConfirmResult.NOT_SENT_YET]).
     *
     * Переход SENT → CONFIRMED — ТОЧЕЧНЫЙ conditional UPDATE
     * ([ContributionRepository.confirmIfSent], MINOR-2 ревью M5): запись всей строки из
     * устаревшего чтения (мутация сущности) тихо откатила бы параллельную правку суммы.
     * 0 строк при статусе SENT на момент чтения — статус изменился гонкой →
     * [ConfirmResult.STATUS_CONFLICT] («Статус уже изменился, обновите страницу»).
     *
     * @throws AccessDeniedException нет прав (MEMBER / treasurer чужого события / чужой workspace
     *         / именинник своего активного события — anti-spoiler (b)).
     */
    @Transactional
    fun confirmContribution(
        workspaceId: Long,
        eventId: Long,
        contributionId: Long,
        actingUserId: Long,
    ): ConfirmResult {
        val (_, myMemberId) = requireCollectionManager(workspaceId, eventId, actingUserId)
        val contribution = requireContributionInEvent(contributionId, eventId)
        return when (contribution.status) {
            PaymentStatus.PENDING -> ConfirmResult.NOT_SENT_YET
            PaymentStatus.CONFIRMED -> ConfirmResult.ALREADY_CONFIRMED
            PaymentStatus.SENT -> {
                // Точечный conditional UPDATE (lost-update, MINOR-2 ревью M5) — пишет только
                // status + audit-поля; сущность НЕ мутируем (flush всей строки не будет).
                val updated = contributionRepository.confirmIfSent(contributionId, myMemberId, Instant.now())
                if (updated == 1) ConfirmResult.CONFIRMED else ConfirmResult.STATUS_CONFLICT
            }
        }
    }

    /**
     * Изменение суммы взноса (POST .../collections/{id}/amount) — права §13.7: только **ADMIN
     * команды** (роль ADMIN в workspace) и **treasurer ЭТОГО сбора**; MEMBER → 403, treasurer
     * чужого события → 403. Валидация суммы > 0 (форма — `AmountForm`; здесь defensive-`require`).
     * Audit изменения — `updated_at` (§13.11, проставляется явно в точечном UPDATE).
     *
     * Запись — ТОЧЕЧНЫЙ UPDATE amount + updated_at ([ContributionRepository.updateAmount],
     * MINOR-2 ревью M5): audit-поля и статус не затираются; одновременные правки суммы —
     * last-write-wins (приемлемо: право менять сумму есть у обоих менеджеров).
     *
     * @throws AccessDeniedException нет прав.
     * @throws IllegalArgumentException сумма ≤ 0.
     */
    @Transactional
    fun changeAmount(
        workspaceId: Long,
        eventId: Long,
        contributionId: Long,
        actingUserId: Long,
        amount: Int,
    ) {
        requireCollectionManager(workspaceId, eventId, actingUserId)
        requireContributionInEvent(contributionId, eventId) // изоляция: взнос чужого события → 403
        require(amount > 0) { "Сумма взноса должна быть больше нуля" }
        // Точечный UPDATE (lost-update, MINOR-2 ревью M5) — не затирает audit-поля сущности.
        contributionRepository.updateAmount(contributionId, amount, Instant.now())
    }

    /**
     * Внеочередное напоминание плательщику (M7.5, §0.2 п.6): кнопка «Напомнить» в строке PENDING
     * таблицы сбора. `PAYMENT_REMINDER` с `remind_no = 1 + число существующих PAYMENT_REMINDER
     * пары (event, payer)` — та же формула серии, что у крона
     * ([com.birthday.app.birthday.scheduler.BirthdayWorkspaceProcessor.applyPaymentReminders]):
     * повторные клики увеличивают серию (1, 2, 3...), а дедуп одного номера обеспечивает уникат
     * V7 `(event, member, type, remind_no)` — параллельный клик с тем же remind_no → no-op
     * enqueue без дублей. Если первый номер серии занят (гонка с кроном/вторым кликом между
     * `count` и `enqueue` — enqueue вернёт null), один повтор со сдвинутым номером
     * (`remind_no+1`); если занят и он — честный [RemindResult.DUPLICATE] (MINOR-1 ревью M7.5).
     *
     * Права §13.7 ([requireCollectionManager]): treasurer ЭТОГО события или ADMIN workspace;
     * MEMBER / treasurer чужого сбора / именинник своего активного события → 403.
     *
     * @throws AccessDeniedException нет прав.
     * @throws IllegalStateException Defensive: плательщик не найден (FK NOT NULL + CASCADE V6
     *         не допускают сирот; fail loud, паттерн [com.birthday.app.notification.NotificationContentBuilder]).
     */
    @Transactional
    fun remindPayer(
        workspaceId: Long,
        eventId: Long,
        contributionId: Long,
        actingUserId: Long,
    ): RemindResult {
        val (event, _) = requireCollectionManager(workspaceId, eventId, actingUserId)
        val contribution = requireContributionInEvent(contributionId, eventId)
        if (contribution.status != PaymentStatus.PENDING) return RemindResult.NOT_PENDING
        val payer = workspaceMemberRepository.findByWorkspaceIdAndId(workspaceId, contribution.payerMemberId!!)
            ?: throw IllegalStateException(
                "Плательщик member=${contribution.payerMemberId} взноса $contributionId не найден " +
                    "в workspace $workspaceId"
            )
        val remindNo = 1 + notificationLogRepository.countByEventIdAndMemberIdAndType(
            eventId, payer.id!!, NotificationType.PAYMENT_REMINDER,
        ).toInt()
        // Гонка (крон/второй клик между count и enqueue): первый номер серии мог быть занят —
        // enqueue вернёт null (дедуп униката V7). Один повтор со сдвинутым номером.
        if (dispatcher.enqueuePaymentReminder(event, payer, remindNo) != null) {
            return RemindResult.REMINDED
        }
        if (dispatcher.enqueuePaymentReminder(event, payer, remindNo + 1) != null) {
            return RemindResult.REMINDED
        }
        // Оба номера серии заняты — честный результат: дубль в outbox НЕ создан (MINOR-1).
        return RemindResult.DUPLICATE
    }

    /**
     * Блок «Мои взносы» дашборда (M7.5, §0.2 п.6, §0.2 дефект 6): взносы пользователя как
     * ПЛАТЕЛЬЩИКА по ВСЕМ его командам (не только активному workspace), события НЕ COMPLETED.
     * Сортировка — по дате события, затем id взноса (детерминированный порядок).
     *
     * Anti-spoiler (§7): плательщик никогда не именинник (взносы создаются для всех КРОМЕ него),
     * wish-текст в [MyContributionRow] не включается. Изоляция: memberIds — записи самого
     * пользователя (`findByUserId`), «чужие» взносы выборке не попадают.
     */
    @Transactional(readOnly = true)
    fun listMyContributions(userId: Long): List<MyContributionRow> {
        val myMemberIds = workspaceMemberRepository.findByUserId(userId).mapNotNull { it.id }
        if (myMemberIds.isEmpty()) return emptyList()
        val contributions = contributionRepository.findByPayerMemberIdIn(myMemberIds)
        if (contributions.isEmpty()) return emptyList()
        val activeEvents = birthdayEventRepository
            .findAllById(contributions.map { it.eventId!! }.distinct())
            .filter { it.status != BirthdayEventStatus.COMPLETED } // завершённое событие — не «мои взносы»
            .associateBy { it.id }
        return contributions.mapNotNull { contribution ->
            val event = activeEvents[contribution.eventId] ?: return@mapNotNull null
            toMyContributionRow(contribution, event)
        }.sortedWith(compareBy({ it.eventDate }, { it.contributionId }))
    }

    /**
     * Карточка «Ваш взнос» на детали события (M7.5, §0.2 п.6): взнос действующего пользователя
     * по ЭТОМУ событию, если он у него есть. `null` — взноса нет (member без взноса / нет
     * member-записи) — карточка не рендерится.
     *
     * Изоляция (правило 1 AGENTS.md): не member workspace → [AccessDeniedException] (тот же
     * гейт, что у EventService.getEventDetail — страница и так стоит за ним). Anti-spoiler не
     * ломается: плательщик ≠ именинник (взносы создаются для всех КРОМЕ него), а своё активное
     * событие именинник и так не видит (403 в [com.birthday.app.birthday.service.EventService.getEventDetail]).
     */
    @Transactional(readOnly = true)
    fun getMyEventContribution(workspaceId: Long, eventId: Long, actingUserId: Long): MyContributionRow? {
        workspaceService.roleInWorkspace(workspaceId, actingUserId)
            ?: throw AccessDeniedException("Нет доступа к workspace $workspaceId")
        val myMemberId = workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, actingUserId)?.id
            ?: return null
        val contribution = contributionRepository.findByEventIdAndPayerMemberId(eventId, myMemberId) ?: return null
        val event = birthdayEventRepository.findByWorkspaceIdAndId(workspaceId, eventId) ?: return null
        return toMyContributionRow(contribution, event)
    }

    // ------------------------------------------------------------------
    // Внутреннее
    // ------------------------------------------------------------------

    /** Контекст менеджера сбора: событие + member id действующего пользователя. */
    private data class ManagerContext(val event: BirthdayEvent, val myMemberId: Long)

    /**
     * Права на управление сбором (§13.7): ADMIN workspace ИЛИ treasurer ЭТОГО события.
     * Чужой workspace / не member → [AccessDeniedException] (403).
     *
     * **Anti-spoiler путь (b)** (§7, правило 2 AGENTS.md, MINOR-1 ревью M5): залогиненный
     * именинник не видит статусы взносов своего АКТИВНОГО события (статус ≠ COMPLETED) —
     * 403 по прямому URL таблицы сбора/confirm/amount, даже если он ADMIN workspace (иначе
     * sequential id обошёл бы 403 detail-страницы). Предикат — [EventSpoilerGuard] (тот же,
     * что в EventService.listEventsForUser/getEventDetail — правило не дублируется и не
     * разъезжается). COMPLETED-событие имениннику-менеджеру видно.
     */
    private fun requireCollectionManager(workspaceId: Long, eventId: Long, actingUserId: Long): ManagerContext {
        val role = workspaceService.roleInWorkspace(workspaceId, actingUserId)
            ?: throw AccessDeniedException("Нет доступа к workspace $workspaceId")
        val event = birthdayEventRepository.findByWorkspaceIdAndId(workspaceId, eventId)
            ?: throw AccessDeniedException("Событие не найдено в этом workspace")
        // Членство подтверждено roleInWorkspace ≠ null → member точно есть.
        val myMemberId = workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, actingUserId)!!.id!!
        if (EventSpoilerGuard.isOwnActiveEvent(event, myMemberId)) {
            throw AccessDeniedException("Своё активное событие недоступно (anti-spoiler)")
        }
        val isTreasurer = event.treasurerMemberId == myMemberId
        if (role != WorkspaceMemberRole.ADMIN && !isTreasurer) {
            throw AccessDeniedException(
                "Управление сбором доступно только администратору команды и treasurer'у этого сбора"
            )
        }
        return ManagerContext(event, myMemberId)
    }

    /** Взнос события по id (изоляция: взнос чужого события → не найден → 403). */
    private fun requireContributionInEvent(contributionId: Long, eventId: Long): Contribution =
        contributionRepository.findByIdAndEventId(contributionId, eventId)
            ?: throw AccessDeniedException("Взнос не найден в этом сборе")

    /**
     * View-DTO «Мои взносы» из взноса + события (M7.5). [paymentToken] попадает в DTO ТОЛЬКО
     * для самого плательщика (дашборд / карточка «Ваш взнос») — JPA-сущность в шаблон не
     * отдаётся; inviteToken/magicToken сюда не входят никогда.
     */
    private fun toMyContributionRow(contribution: Contribution, event: BirthdayEvent): MyContributionRow =
        MyContributionRow(
            contributionId = contribution.id!!,
            workspaceId = event.workspaceId!!, // NOT NULL в БД (V5)
            eventId = event.id!!,
            birthdayMemberName = resolveMemberName(event.workspaceId, event.birthdayMemberId),
            eventDate = event.eventDate,
            amount = contribution.amount,
            status = contribution.status,
            paymentToken = contribution.paymentToken,
            canMarkSent = contribution.status == PaymentStatus.PENDING,
        )

    private fun resolveMemberName(workspaceId: Long?, memberId: Long?): String =
        workspaceId?.let { wsId ->
            memberId?.let { mId ->
                workspaceMemberRepository.findByWorkspaceIdAndId(wsId, mId)?.displayName
            }
        } ?: FALLBACK_MEMBER_NAME

    /** Отображение времени в таблице сбора: UTC «yyyy-MM-dd HH:mm» (в БД — UTC, §10). */
    private fun formatInstant(instant: Instant): String =
        instant.atZone(ZoneOffset.UTC).format(DISPLAY_TIME_FORMAT)

    /**
     * Уникальный payment_token: 16 криптостойких байт → Base64-url без padding (≥128 бит,
     * правило 4 AGENTS.md). Коллизию отсекаем prelim-проверкой [ContributionRepository.existsByPaymentToken]
     * с retry; финальный guard — UNIQUE-констрейнт БД (V6). Паттерн magic_token (EventService).
     */
    private fun generateUniquePaymentToken(): String {
        repeat(MAX_TOKEN_ATTEMPTS) {
            val bytes = ByteArray(PAYMENT_TOKEN_BYTES)
            secureRandom.nextBytes(bytes)
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            if (!contributionRepository.existsByPaymentToken(token)) return token
        }
        throw IllegalStateException("Не удалось сгенерировать уникальный payment_token")
    }

    companion object {
        private const val PAYMENT_TOKEN_BYTES = 16 // 128 бит (правило 4 AGENTS.md)
        private const val MAX_TOKEN_ATTEMPTS = 10
        private const val FALLBACK_MEMBER_NAME = "Коллега"
        private val DISPLAY_TIME_FORMAT: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        private val secureRandom = SecureRandom()
    }
}