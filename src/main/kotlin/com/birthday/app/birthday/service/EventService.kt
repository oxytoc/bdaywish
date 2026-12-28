package com.birthday.app.birthday.service

import com.birthday.app.birthday.dto.EventDetailData
import com.birthday.app.birthday.dto.OwnTreasurerBlock
import com.birthday.app.birthday.dto.WishPageData
import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.colleague.dto.MemberOption
import com.birthday.app.payment.service.PaymentDetailsResolver
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.tenant.service.WorkspaceService
import org.springframework.context.annotation.Lazy
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.Year
import java.time.ZoneOffset
import java.util.Base64

/**
 * События дня рождения и вишлист-формы (PLAN.md §5 M3, §6 сценарий 2, §4.4, §7).
 *
 * Мультитенантность и изоляция (правило 1 AGENTS.md, RLS НЕ используем): все операции идут
 * через проверку членства/роли текущего пользователя в [WorkspaceService]; чужой workspace →
 * [AccessDeniedException] → 403 (паттерн [com.birthday.app.colleague.service.MemberService]).
 * Управление (создание события, запрос вишлиста) — только **ADMIN**; список — всем членам.
 *
 * **Anti-spoiler путь (b)** (§7, правило 2 AGENTS.md): [listEventsForUser] скрывает от
 * залогиненного именинника его СОБСТВЕННЫЕ активные события (статус ≠ COMPLETED) — фильтрация
 * на уровне сервисного слоя, не только в UI. COMPLETED-событие имениннику видно (событие
 * больше не «активно» — решение M3, задокументировано). Путь (a) — публичный `/wish/{token}`:
 * [getWishPageData] возвращает [WishPageData] только с именем + датой + состоянием формы.
 *
 * **29 февраля** (конвенция M3, примечание PLAN §4.4): `event_date` для невисокосного года =
 * **28 февраля** (последний день февраля; альтернатива 1 марта не выбрана) — [computeEventDate].
 *
 * **TTL magic_token** (решение M3, §7): `magicTokenExpiresAt` = `event_date` + 3 дня
 * (UTC-полночь + 3 дня). Бизнес-гейт вишлист-формы — статус события; TTL — defense-in-depth.
 *
 * **Статусы в M3–M5:** создание → UPCOMING; ручной UPCOMING→WISH_REQUESTED ([markWishRequested],
 * admin-override до крона M4 — нужен для e2e-тестируемости UI-потока); сохранение вишлиста →
 * WISH_RECEIVED ([saveWish]); WISH_REQUESTED/WISH_RECEIVED → FUNDRAISING ([startFundraisingInternal],
 * хук крона M4 + взносы/уведомления M5 — см.
 * [com.birthday.app.birthday.scheduler.BirthdayWorkspaceProcessor]). COMPLETED — логика M6.
 * В M5 также: treasurer из workspace-defaults при создании, настройки события
 * ([updateEventSettings]) и детальная страница ([getEventDetail]).
 *
 * **wish_type на форме:** только GIFT и MONEY (решение M3); NONE = «нет ответа» проставляется
 * логикой крона в M4 (§13.2), [saveWish] его не принимает.
 */
@Service
class EventService(
    private val birthdayEventRepository: BirthdayEventRepository,
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val workspaceService: WorkspaceService,
    private val detailsResolver: PaymentDetailsResolver,
    // @Lazy — разрыв цикла EventService → FundraisingTrigger → EventService (M7.2, §13.21):
    // триггер переиспользует [startFundraisingInternal], а событийные хуки (saveWish /
    // assignTreasurer / updateEventSettings) вызываются из этого сервиса.
    @Lazy private val fundraisingTrigger: FundraisingTrigger,
) {

    /**
     * Создаёт событие дня рождения на `[year]` (только ADMIN): `event_date` из `birth_date`
     * коллеги (29 фев → 28 фев в невисокосный), статус UPCOMING, magic_token (≥128 бит, retry
     * + UNIQUE-констрейнт БД) и обязательный TTL [MAGIC_TOKEN_TTL_DAYS] дней (§7).
     *
     * Дубль `(member, event_date)` — уникат V5: prelim-проверка [existsByBirthdayMemberIdAndEventDate],
     * финальный guard — констрейнт БД (TOCTOU двух админов → [BirthdayEventDuplicateException],
     * паттерн MemberService.createMember / V8).
     *
     * @throws AccessDeniedException если acting не ADMIN или member не найден в workspace
     *         (изоляция: «чужой» member → ошибка, правило 1 AGENTS.md).
     * @throws BirthdayEventDuplicateException событие на этот год уже существует.
     */
    @Transactional
    fun createEvent(workspaceId: Long, birthdayMemberId: Long, year: Int, actingUserId: Long): BirthdayEvent {
        requireAdmin(workspaceId, actingUserId)
        val member = requireMemberInWorkspace(workspaceId, birthdayMemberId)
        return createEventCore(workspaceId, member, year)
    }

    /**
     * Внутреннее (системное) создание события БЕЗ admin-контекста — вызывается кроном M4
     * ([com.birthday.app.birthday.scheduler.BirthdayWorkspaceProcessor], системный актор без
     * пользовательской сессии). Логика создания (event_date, magic_token ≥128 бит + TTL, UPCOMING,
     * уникат `(member, event_date)`) identична [createEvent] — общий [createEventCore]; отличается
     * только отсутствие [requireAdmin] (крон не «действует от имени» пользователя).
     *
     * @throws AccessDeniedException member не найден в workspace (защита; крон передаёт своего member).
     * @throws BirthdayEventDuplicateException событие на этот год уже существует (TOCTOU-гонка).
     */
    @Transactional
    fun createEventInternal(workspaceId: Long, birthdayMemberId: Long, year: Int): BirthdayEvent {
        val member = requireMemberInWorkspace(workspaceId, birthdayMemberId)
        return createEventCore(workspaceId, member, year)
    }

    /** Ядро создания события: расчёт [eventDate], проверка униката и INSERT (общее для admin/internal). */
    private fun createEventCore(workspaceId: Long, member: WorkspaceMember, year: Int): BirthdayEvent {
        val eventDate = computeEventDate(member.birthDate, year)
        if (birthdayEventRepository.existsByBirthdayMemberIdAndEventDate(member.id!!, eventDate)) {
            throw BirthdayEventDuplicateException()
        }
        return try {
            birthdayEventRepository.save(
                BirthdayEvent().apply {
                    this.workspaceId = workspaceId
                    this.birthdayMemberId = member.id
                    // M5 (§5): treasurer из workspace-defaults, если задан (иначе null — переход
                    // в FUNDRAISING без treasurer'а кроном пропускается, §4.4; назначение/переназначение
                    // — страница события [updateEventSettings]). Именинник исключается (M7.1, §0.2 п.2).
                    treasurerMemberId = resolveDefaultTreasurer(workspaceId, member.id!!)
                    status = BirthdayEventStatus.UPCOMING
                    this.eventDate = eventDate
                    magicToken = generateUniqueMagicToken()
                    magicTokenExpiresAt = eventDate.atStartOfDay(ZoneOffset.UTC)
                        .plusDays(MAGIC_TOKEN_TTL_DAYS)
                        .toInstant()
                }
            )
        } catch (e: DataIntegrityViolationException) {
            // TOCTOU: между exists-проверкой и INSERT другой админ мог создать то же
            // (member, event_date) — unique-констрейнт uq_birthday_events_member_date (V5)
            // отклоняет INSERT → friendly-ошибка (паттерн MemberService.createMember).
            throw BirthdayEventDuplicateException()
        }
    }

    /**
     * Ручной переход UPCOMING → WISH_REQUESTED (только ADMIN; «Запросить вишлист» в UI).
     * В M3 — admin-override и способ e2e-тестируемости UI-потока до крона M4 (крон отправит
     * опрос автоматически и разослает ссылку на `/wish/{token}` через notification-каналы).
     * Уведомления НЕ отправляет (wiring — M4).
     *
     * @throws AccessDeniedException если acting не ADMIN или событие не найдено в workspace
     *         (изоляция: чужое событие → 403).
     * @throws InvalidEventTransitionException статус ≠ UPCOMING (повторный/недопустимый переход).
     */
    @Transactional
    fun markWishRequested(eventId: Long, workspaceId: Long, actingUserId: Long): BirthdayEvent {
        requireAdmin(workspaceId, actingUserId)
        return markWishRequestedCore(eventId, workspaceId)
    }

    /**
     * Внутренний (системный) переход UPCOMING → WISH_REQUESTED БЕЗ admin-контекста — вызывается
     * кроном M4 в окне `days_until <= ask_wish_days_before` (§10). Логика перехода идентична
     * [markWishRequested] (общий [markWishRequestedCore]); отличается только отсутствие
     * [requireAdmin]. Уведомление в outbox ставит вызывающий код ([NotificationDispatcher]) —
     * в той же транзакции (outbox-паттерн §4.6).
     *
     * @throws AccessDeniedException событие не найдено в workspace.
     * @throws InvalidEventTransitionException статус ≠ UPCOMING.
     */
    @Transactional
    fun markWishRequestedInternal(eventId: Long, workspaceId: Long): BirthdayEvent =
        markWishRequestedCore(eventId, workspaceId)

    /** Ядро перехода UPCOMING → WISH_REQUESTED (общее для admin/internal-вариантов). */
    private fun markWishRequestedCore(eventId: Long, workspaceId: Long): BirthdayEvent {
        val event = birthdayEventRepository.findByWorkspaceIdAndId(workspaceId, eventId)
            ?: throw AccessDeniedException("Событие не найдено в этом workspace")
        if (event.status != BirthdayEventStatus.UPCOMING) {
            throw InvalidEventTransitionException(
                "Запрос вишлиста возможен только для события в статусе UPCOMING"
            )
        }
        event.status = BirthdayEventStatus.WISH_REQUESTED
        return event
    }

    /**
     * Внутренний (системный) переход WISH_REQUESTED/WISH_RECEIVED → FUNDRAISING — старт сбора
     * в окне `days_until <= start_fundraising_days_before` (§10, §13.2). Если именинник не ответил
     * (статус ещё WISH_REQUESTED) — ставит `wish_type = MONEY` («Пожелание не указано — собираем
     * деньгами», §13.2); при WISH_RECEIVED сохраняет выбранный именинником `wish_type` (GIFT/MONEY).
     *
     * **Требование treasurer'а (M5, §4.4/§5):** переход выполняется только если
     * `treasurer_member_id != null`; иначе — [FundraisingStartResult.SKIPPED_NO_TREASURER]
     * (событие остаётся в WISH_*, НИКАКИХ изменений; кроном логируется и пропускается — не
     * исключение, чтобы не ронять обработку остальных событий/команд). Админ видит предупреждение
     * в UI события/списка и назначает treasurer'а ([updateEventSettings]).
     *
     * Contributions и первичное уведомление о сборе (FUNDRAISING_START) — хук крона
     * ([com.birthday.app.birthday.scheduler.BirthdayWorkspaceProcessor]) после [FundraisingStartResult.STARTED]
     * (§5 M5, §6 сценарий 3): здесь только статусный переход.
     *
     * @throws AccessDeniedException событие не найдено в workspace.
     * @throws InvalidEventTransitionException статус ∉ {WISH_REQUESTED, WISH_RECEIVED}.
     */
    @Transactional
    fun startFundraisingInternal(eventId: Long, workspaceId: Long): FundraisingStartResult {
        val event = birthdayEventRepository.findByWorkspaceIdAndId(workspaceId, eventId)
            ?: throw AccessDeniedException("Событие не найдено в этом workspace")
        if (event.status != BirthdayEventStatus.WISH_REQUESTED && event.status != BirthdayEventStatus.WISH_RECEIVED) {
            throw InvalidEventTransitionException(
                "Старт сбора возможен только из статусов WISH_REQUESTED/WISH_RECEIVED"
            )
        }
        if (event.treasurerMemberId == null) {
            // §4.4: запрет запуска FUNDRAISING без treasurer'а — уровень приложения (M5).
            return FundraisingStartResult.SKIPPED_NO_TREASURER
        }
        if (event.status == BirthdayEventStatus.WISH_REQUESTED) {
            // Нет ответа именинника → собираем деньгами (§13.2). WISH_RECEIVED — wish_type сохраняется.
            event.wishType = WishType.MONEY
        }
        event.status = BirthdayEventStatus.FUNDRAISING
        return FundraisingStartResult.STARTED
    }

    /**
     * Внутренний (системный) переход в COMPLETED — выполняет cron после того, как `event_date`
     * наступил/прошёл (PLAN.md §5 M6, §13.2: … → FUNDRAISING → COMPLETED). Допустим из ЛЮБОГО
     * статуса, кроме COMPLETED: событие закрывается и если не дошло до FUNDRAISING (например,
     * не было treasurer'а — §4.4; после даты событие не должно «висеть» активным). Идемпотентен:
     * повторный вызов для COMPLETED — no-op.
     *
     * COMPLETED-событие становится видимым имениннику (anti-spoiler §7: скрыты только АКТИВНЫЕ
     * события — [EventSpoilerGuard.isOwnActiveEvent]); напоминания о сборах для него прекращаются
     * (гейт статуса в [com.birthday.app.birthday.scheduler.BirthdayWorkspaceProcessor]).
     *
     * Событие на СЛЕДУЮЩИЙ год создаёт [com.birthday.app.birthday.scheduler.BirthdayWorkspaceProcessor.autoCreateEvents]
     * (ближайший ДР: дата этого года уже прошла → следующий год), уникат `(member, event_date)` V5
     * исключает дубли.
     *
     * @throws AccessDeniedException событие не найдено в workspace.
     */
    @Transactional
    fun completeEventInternal(eventId: Long, workspaceId: Long): BirthdayEvent {
        val event = birthdayEventRepository.findByWorkspaceIdAndId(workspaceId, eventId)
            ?: throw AccessDeniedException("Событие не найдено в этом workspace")
        if (event.status != BirthdayEventStatus.COMPLETED) {
            event.status = BirthdayEventStatus.COMPLETED
        }
        return event
    }

    /**
     * Настройки события (только ADMIN; «страница события», PLAN.md §5 M5, §3 п.3, §6 сценарий 1):
     * treasurer сбора + кастомные реквизиты `custom_payment_details` (per-field override реквизитов
     * workspace — формат `{method, account, bank}`, см. [BirthdayEvent.customPaymentDetails]).
     *
     * Переназначение treasurer'а допустимо как до, так и после FUNDRAISING (§5 M5). Пустой
     * treasurerMemberId → «не назначен» (FUNDRAISING без него кроном пропускается). Реквизиты:
     * все поля пустые → `customPaymentDetails = null` (нет override); иначе — map из непустых ключей.
     *
     * **Тreasurer ≠ именинник** (MINOR-1 ревью M5): именинник не участвует в сборе своего
     * события (anti-spoiler §7 — взносы и `/pay`-ссылки на него не создаются, таблица сбора
     * от него скрыта [EventSpoilerGuard]), поэтому назначение его treasurer'ом отклоняется.
     *
     * После изменения — событийный старт сбора (M7.2, §13.21): если статус WISH_* и окно
     * сбора наступило в TZ команды, сбор стартует сразу (та же транзакция).
     *
     * @throws AccessDeniedException если acting не ADMIN или событие не найдено в workspace
     *         (изоляция: чужое событие → 403); treasurer не из workspace → 403.
     * @throws BirthdayMemberTreasurerException treasurer == именинник события.
     */
    @Transactional
    fun updateEventSettings(
        workspaceId: Long,
        eventId: Long,
        actingUserId: Long,
        treasurerMemberId: Long?,
        customPaymentDetails: Map<String, Any>?,
    ): BirthdayEvent {
        requireAdmin(workspaceId, actingUserId)
        val event = birthdayEventRepository.findByWorkspaceIdAndId(workspaceId, eventId)
            ?: throw AccessDeniedException("Событие не найдено в этом workspace")
        if (treasurerMemberId != null) {
            // Treasurer обязан быть членом ЭТОГО workspace (изоляция, правило 1 AGENTS.md).
            requireMemberInWorkspace(workspaceId, treasurerMemberId)
            // Именинник не может быть ответственным за сбор своего события (MINOR-1 ревью M5).
            if (treasurerMemberId == event.birthdayMemberId) {
                throw BirthdayMemberTreasurerException()
            }
        }
        event.treasurerMemberId = treasurerMemberId
        event.customPaymentDetails = customPaymentDetails
        // M7.2 (§13.21): смена treasurer'а — событийный триггер старта сбора: если статус
        // WISH_* и окно сбора наступило в TZ команды, сбор стартует сразу (та же транзакция).
        triggerStartIfDue(event)
        return event
    }

    /**
     * Назначение treasurer'а события (M7.1, PLAN §5, §13.14: **управление ≠ просмотр**) —
     * отдельный путь для ADMIN-именинника: назначить ответственного за сбор своего события можно,
     * НЕ открывая его детали (anti-spoiler (b): [getEventDetail] для своего активного события
     * по-прежнему 403 — просмотр деталей/взносов запрещён, управление разрешено).
     *
     * В отличие от [updateEventSettings] не трогает реквизиты и не возвращает спойлерных данных —
     * только факт назначения (вызывающий контроллер редиректит на список событий + flash).
     * Переназначение допустимо на любом статусе (как и в [updateEventSettings]).
     *
     * После назначения — событийный старт сбора (M7.2, §13.21): если статус WISH_* и окно
     * сбора наступило в TZ команды, сбор стартует сразу (та же транзакция).
     *
     * @throws AccessDeniedException если acting не ADMIN, событие не найдено в workspace или
     *         treasurer не из workspace (изоляция, правило 1 AGENTS.md).
     * @throws BirthdayMemberTreasurerException treasurer == именинник события.
     */
    @Transactional
    fun assignTreasurer(
        workspaceId: Long,
        eventId: Long,
        actingUserId: Long,
        treasurerMemberId: Long,
    ): BirthdayEvent {
        requireAdmin(workspaceId, actingUserId)
        val event = birthdayEventRepository.findByWorkspaceIdAndId(workspaceId, eventId)
            ?: throw AccessDeniedException("Событие не найдено в этом workspace")
        // Treasurer обязан быть членом ЭТОГО workspace (изоляция, правило 1 AGENTS.md).
        requireMemberInWorkspace(workspaceId, treasurerMemberId)
        // Именинник не может быть ответственным за сбор своего события (MINOR-1 ревью M5).
        if (treasurerMemberId == event.birthdayMemberId) {
            throw BirthdayMemberTreasurerException()
        }
        event.treasurerMemberId = treasurerMemberId
        // M7.2 (§13.21): назначение treasurer'а — событийный триггер старта сбора: если статус
        // WISH_* и окно сбора наступило в TZ команды, сбор стартует сразу (та же транзакция).
        triggerStartIfDue(event)
        return event
    }

    /**
     * Детальная страница события (PLAN.md §5 M5, §3 п.3): данные + treasurer + кастомные реквизиты
     * для предзаполнения формы. Доступ — члену workspace (чужой → 403).
     *
     * **Anti-spoiler путь (b)** (§7, правило 2 AGENTS.md): залогиненный именинник НЕ видит детали
     * своего активного события (статус ≠ COMPLETED) — [AccessDeniedException] → 403 (предикат
     * [EventSpoilerGuard] — тот же, что в [listEventsForUser] и таблице сбора
     * [com.birthday.app.payment.service.PaymentService]; COMPLETED — видно).
     *
     * @throws AccessDeniedException не member workspace / событие чужого workspace / именинник
     *         смотрит своё активное событие.
     */
    fun getEventDetail(workspaceId: Long, eventId: Long, actingUserId: Long): EventDetailData {
        requireMember(workspaceId, actingUserId)
        val event = birthdayEventRepository.findByWorkspaceIdAndId(workspaceId, eventId)
            ?: throw AccessDeniedException("Событие не найдено в этом workspace")
        val myMemberId = workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, actingUserId)?.id
        if (EventSpoilerGuard.isOwnActiveEvent(event, myMemberId)) {
            throw AccessDeniedException("Своё активное событие недоступно (anti-spoiler)")
        }
        val names = workspaceMemberRepository.findByWorkspaceId(workspaceId)
            .associate { it.id!! to it.displayName }
        val custom = event.customPaymentDetails
        return EventDetailData(
            eventId = event.id!!,
            eventDate = event.eventDate,
            birthdayMemberId = event.birthdayMemberId!!,
            birthdayMemberName = names[event.birthdayMemberId] ?: FALLBACK_MEMBER_NAME,
            status = event.status,
            wishType = event.wishType,
            wishText = event.wishText,
            treasurerMemberId = event.treasurerMemberId,
            treasurerName = event.treasurerMemberId?.let { names[it] },
            customPaymentMethod = detailsResolver.parseMethod(custom?.get(PaymentDetailsResolver.KEY_METHOD)),
            customPaymentAccount = (custom?.get(PaymentDetailsResolver.KEY_ACCOUNT) as? String),
            customPaymentBank = (custom?.get(PaymentDetailsResolver.KEY_BANK) as? String),
            hasCollections = event.status == BirthdayEventStatus.FUNDRAISING ||
                event.status == BirthdayEventStatus.COMPLETED,
        )
    }

    /**
     * Публичное сохранение вишлиста по magic-токену (POST `/wish/{token}`, без логина).
     *
     * Поиск — с pessimistic-локом строки ([findByMagicTokenForUpdate], паттерн claim-flow):
     * параллельные сабмиты одного токена сериализуются; допустим last-write-wins (второй сабмит
     * редактирует уже сохранённый вишлист при WISH_RECEIVED), токен НЕ гасится — повторное
     * сохранение/редактирование разрешено, пока статус ∈ {WISH_REQUESTED, WISH_RECEIVED}
     * (решение M3: после FUNDRAISING форма закрыта).
     *
     * Проверки: TTL токена (истёк → [InvalidWishTokenException], defense-in-depth поверх
     * статус-гейта) → статус формы ([WishFormClosedException]) → текст при GIFT
     * ([WishTextRequiredException]). NONE не принимается (§13.2 — значение крона M4).
     *
     * После сохранения — событийный запуск сбора (M7.2, §13.21): если treasurer назначен
     * и окно сбора наступило в TZ команды, переход в FUNDRAISING + взносы + outbox выполняются
     * в той же транзакции (без ожидания крона); иначе событие дождётся крона.
     *
     * @throws InvalidWishTokenException токен не найден или истёк.
     * @throws WishFormClosedException приём вишлиста закрыт (UPCOMING/FUNDRAISING/COMPLETED).
     * @throws WishTextRequiredException GIFT без текста пожелания.
     */
    @Transactional
    fun saveWish(rawToken: String, wishType: WishType, wishText: String?): BirthdayEvent {
        val event = birthdayEventRepository.findByMagicTokenForUpdate(rawToken)
            ?: throw InvalidWishTokenException()
        if (event.magicTokenExpiresAt.isBefore(Instant.now())) {
            throw InvalidWishTokenException()
        }
        if (event.status != BirthdayEventStatus.WISH_REQUESTED &&
            event.status != BirthdayEventStatus.WISH_RECEIVED
        ) {
            throw WishFormClosedException()
        }
        // NONE = «нет ответа» — проставляется кроном M4 (§13.2), через публичную форму не принимается.
        require(wishType != WishType.NONE) { "wish_type NONE не устанавливается через публичную форму" }
        val trimmedText = wishText?.trim()?.takeIf { it.isNotEmpty() }
        if (wishType == WishType.GIFT && trimmedText == null) {
            throw WishTextRequiredException()
        }
        event.wishType = wishType
        event.wishText = trimmedText
        event.status = BirthdayEventStatus.WISH_RECEIVED
        // M7.2 (§13.21): событийный старт сбора — если treasurer назначен и окно сбора наступило
        // (в TZ команды), сбор стартует сразу, не дожидаясь крона; иначе no-op (дождётся крона).
        // REQUIRED-транзакция [FundraisingTrigger.tryStartForEvent] присоединяется к этой:
        // вишлист + переход + взносы + outbox — атомарно.
        triggerStartIfDue(event)
        return event
    }

    /**
     * Событийный запуск сбора после изменения события (M7.2, §13.21): окно/статус/treasurer
     * проверяет [FundraisingTrigger.tryStartForEvent]; workspace или событие не найдены
     * (defensive) — no-op, событие дождётся крона. Технические ошибки БД не проглатываются,
     * чтобы изменение события, переход, взносы и outbox откатились атомарно.
     */
    private fun triggerStartIfDue(event: BirthdayEvent) {
        val workspaceId = event.workspaceId ?: return
        val workspace = workspaceRepository.findById(workspaceId).orElse(null) ?: return
        fundraisingTrigger.tryStartForEvent(event, workspace)
    }

    /**
     * Данные публичной вишлист-страницы (GET `/wish/{token}`). **Anti-spoiler путь (a)**:
     * возвращает [WishPageData] только с именем именинника + датой + состоянием формы —
     * treasurer/взносы/настройки workspace структурно не попадут в модель.
     *
     * Поиск по токену БЕЗ лока (публичный GET — паттерн claim-flow: лок вне транзакции падает).
     *
     * @throws InvalidWishTokenException токен не найден или истёк TTL.
     */
    fun getWishPageData(rawToken: String): WishPageData {
        val event = birthdayEventRepository.findByMagicToken(rawToken)
            ?: throw InvalidWishTokenException()
        if (event.magicTokenExpiresAt.isBefore(Instant.now())) {
            throw InvalidWishTokenException()
        }
        // Имя именинника: FK ON DELETE CASCADE (V5) гарантирует существование member'а,
        // но defensive-fallback не ломает рендер.
        val memberName = event.workspaceId?.let { wsId ->
            event.birthdayMemberId?.let { mId ->
                workspaceMemberRepository.findByWorkspaceIdAndId(wsId, mId)?.displayName
            }
        } ?: FALLBACK_MEMBER_NAME
        return WishPageData(
            birthdayMemberName = memberName,
            eventDate = event.eventDate,
            wishType = event.wishType,
            wishText = event.wishText,
            formOpen = event.status == BirthdayEventStatus.WISH_REQUESTED ||
                event.status == BirthdayEventStatus.WISH_RECEIVED,
        )
    }

    /**
     * Список событий workspace для UI (доступен ЛЮБОМУ члену; чужой → 403).
     *
     * **Anti-spoiler путь (b)** (§7): события, где текущий пользователь — именинник
     * (`birthday_member_id` = его member'а) и статус ≠ COMPLETED, СКРЫТЫ (фильтрация здесь,
     * на уровне сервиса, а не только в шаблоне; предикат [EventSpoilerGuard] — тот же, что в
     * [getEventDetail] и таблице сбора [com.birthday.app.payment.service.PaymentService]).
     * COMPLETED-событие видно (не «активное»).
     * Сортировка: по дате события, затем id (детерминированный порядок).
     */
    fun listEventsForUser(workspaceId: Long, userId: Long): List<BirthdayEvent> {
        requireMember(workspaceId, userId)
        val myMemberId = workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, userId)?.id
        return birthdayEventRepository.findByWorkspaceId(workspaceId)
            .filterNot { event -> EventSpoilerGuard.isOwnActiveEvent(event, myMemberId) }
            .sortedWith(compareBy({ it.eventDate }, { it.id }))
    }

    /**
     * Нейтральные данные блока «Ваш день рождения: назначьте ответственного за сбор»
     * (M7.1, PLAN §5, §13.14: **управление ≠ просмотр**) — для ADMIN-именинника в списке
     * событий и на дашборде.
     *
     * Возвращает ТОЛЬКО факт события + дату и кандидатов treasurer'а (члены workspace БЕЗ
     * именинника) — без статуса, вишлиста и сумм сбора: блок рендерится там, где своё активное
     * событие иначе скрыто от именинника (anti-spoiler (b): [getEventDetail]/
     * [listEventsForUser] не изменяются — просмотр деталей своего активного события по-прежнему
     * 403). Роль ADMIN проверяет вызывающий контроллер (блок — только для ADMIN); метод
     * проверяет членство — сами данные (свой ДР + имена коллег) спойлером не являются.
     *
     * @return null — у пользователя нет member-записи или нет активного события
     *         (статус ≠ COMPLETED, предикат [EventSpoilerGuard]).
     */
    fun getOwnTreasurerBlock(workspaceId: Long, actingUserId: Long): OwnTreasurerBlock? {
        requireMember(workspaceId, actingUserId)
        val myMemberId = workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, actingUserId)?.id
            ?: return null
        val event = birthdayEventRepository.findByWorkspaceId(workspaceId)
            .sortedBy { it.eventDate }
            .firstOrNull { EventSpoilerGuard.isOwnActiveEvent(it, myMemberId) }
            ?: return null
        return OwnTreasurerBlock(
            eventId = event.id!!,
            eventDate = event.eventDate,
            treasurerAssigned = event.treasurerMemberId != null,
            // Кандидаты — члены workspace БЕЗ именинника (именинник не может быть
            // ответственным за свой сбор; гард — [assignTreasurer]/[updateEventSettings]).
            candidates = workspaceMemberRepository.findByWorkspaceId(workspaceId)
                .filter { it.id != event.birthdayMemberId }
                .map { MemberOption(it.id!!, it.displayName) },
        )
    }

    // ------------------------------------------------------------------
    // Внутреннее
    // ------------------------------------------------------------------

    /**
     * `event_date` дня рождения коллеги в `[year]` из его `birth_date`.
     *
     * **29 февраля (конвенция M3):** в невисокосный год → **28 февраля** (последний день
     * февраля; альтернатива 1 марта не выбрана — решение задокументировано, примечание PLAN §4.4).
     * В високосный год — 29 февраля. Остальные даты — та же день/месяц в `[year]`.
     *
     * `internal` —кроме [EventService] дату использует cron M4
     * ([com.birthday.app.birthday.scheduler.BirthdayWorkspaceProcessor]) для расчёта ближайшего ДР.
     */
    internal fun computeEventDate(birthDate: LocalDate, year: Int): LocalDate {
        val isLeap = Year.of(year).isLeap
        return if (birthDate.monthValue == 2 && birthDate.dayOfMonth == 29 && !isLeap) {
            LocalDate.of(year, 2, 28)
        } else {
            LocalDate.of(year, birthDate.monthValue, birthDate.dayOfMonth)
        }
    }

    private fun requireMember(workspaceId: Long, actorUserId: Long): WorkspaceMemberRole {
        val role = workspaceService.roleInWorkspace(workspaceId, actorUserId)
            ?: throw AccessDeniedException("Нет доступа к workspace $workspaceId")
        return role
    }

    private fun requireAdmin(workspaceId: Long, actorUserId: Long) {
        val role = requireMember(workspaceId, actorUserId)
        if (role != WorkspaceMemberRole.ADMIN) {
            throw AccessDeniedException("Доступно только администратору команды")
        }
    }

    private fun requireMemberInWorkspace(workspaceId: Long, memberId: Long): WorkspaceMember =
        workspaceMemberRepository.findByWorkspaceIdAndId(workspaceId, memberId)
            ?: throw AccessDeniedException("Коллега не найден в этом workspace")

    /**
     * Treasurer по умолчанию для нового события (M5, §5): `workspaces.default_treasurer_member_id`,
     * если задан И принадлежит этому workspace (защита от dangling-значения — FK V3 может обнулиться
     * при удалении колеги). Иначе null — назначение/переназначение на странице события
     * ([updateEventSettings]); без treasurer'а кроном FUNDRAISING пропускается (§4.4).
     *
     * **Именинник исключается** (M7.1, PLAN §0.2 п.2): если default-treasurer команды совпадает с
     * именинником события — treasurer НЕ проставляется (null). Именинник не может быть ответственным
     * за сбор своего события ([updateEventSettings]/[assignTreasurer] отклоняют такое назначение),
     * но раньше событие создавалось УЖЕ с запрещённым treasurer'ом — латентный баг.
     */
    private fun resolveDefaultTreasurer(workspaceId: Long, birthdayMemberId: Long): Long? {
        val defaultId = workspaceRepository.findById(workspaceId).orElse(null)?.defaultTreasurerMemberId
            ?: return null
        if (defaultId == birthdayMemberId) return null
        return workspaceMemberRepository.findByWorkspaceIdAndId(workspaceId, defaultId)?.id
    }

    /**
     * Уникальный magic_token: 16 криптостойких байт → Base64-url без padding (≥128 бит,
     * правило 4 AGENTS.md). Коллизию отсекаем prelim-проверкой [existsByMagicToken] с retry;
     * финальный guard — UNIQUE-констрейнт БД (V5). Паттерн invite_token (MemberService).
     */
    private fun generateUniqueMagicToken(): String {
        repeat(MAX_TOKEN_ATTEMPTS) {
            val bytes = ByteArray(MAGIC_TOKEN_BYTES)
            secureRandom.nextBytes(bytes)
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            if (!birthdayEventRepository.existsByMagicToken(token)) return token
        }
        throw IllegalStateException("Не удалось сгенерировать уникальный magic_token")
    }

    companion object {
        private const val MAGIC_TOKEN_BYTES = 16 // 128 бит (правило 4 AGENTS.md)
        private const val MAX_TOKEN_ATTEMPTS = 10

        /** TTL magic_token = event_date + 3 дня (решение M3, §7; UTC-полночь + 3 дня). */
        private const val MAGIC_TOKEN_TTL_DAYS = 3L

        private const val FALLBACK_MEMBER_NAME = "Коллега"
        private val secureRandom = SecureRandom()
    }
}