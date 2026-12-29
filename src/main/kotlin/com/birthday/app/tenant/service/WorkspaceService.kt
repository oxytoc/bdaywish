package com.birthday.app.tenant.service

import com.birthday.app.tenant.dto.WorkspaceSettingsData
import com.birthday.app.tenant.dto.WorkspaceSettingsForm
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.repository.UserRepository
import jakarta.servlet.http.HttpSession
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import java.time.ZoneId
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.security.SecureRandom
import java.time.LocalDate
import java.util.Base64

/**
 * Управление командами (PLAN.md §5 M1.3, §6 сценарий 1, §13.6/§13.8).
 *
 * Мультитенантность и изоляция (правило 1 AGENTS.md, RLS НЕ используем):
 * все выборки идут только через membership текущего пользователя —
 * [listWorkspacesForUser] фильтрует по `workspace_members.user_id`, [activateWorkspace]
 * и [getActiveWorkspace] проверяют членство (иначе [AccessDeniedException] → 403).
 *
 * Активный workspace (решение §13.6): ключ сессии [SESSION_ATTR_ACTIVE_WORKSPACE]
 * + дубль в `users.last_active_workspace_id`. При логине в сессию кладётся значение
 * из `users.last_active_workspace_id` (лениво, при первом аутентифицированном
 * запросе — [getActiveWorkspace]); dangling-значение (пользователь больше не member)
 * игнорируется: ключ сессии подменяется fallback'ом на первый доступный workspace.
 * GET-путь в БД НЕ пишет (ревью M1.3, MINOR-1): `users.last_active_workspace_id`
 * синхронизируется только мутационными путями ([createWorkspace]/[activateWorkspace]).
 */
@Service
class WorkspaceService(
    private val workspaceRepository: WorkspaceRepository,
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val userRepository: UserRepository,
) {

    /**
     * Создаёт команду + member'ом-ADMIN'ом ставит создателя (его ДР обязателен —
     * `workspace_members.birth_date` NOT NULL, §4.3) и активирует её как текущую.
     * Всё в одной транзакции.
     *
     * @param creatorDisplayName отображаемое имя создателя; null → fullName пользователя,
     *        затем дефолт [DEFAULT_CREATOR_DISPLAY_NAME].
     * @throws AccessDeniedException если пользователь не найден (аутентифицирован, но в БД его нет).
     */
    @Transactional
    fun createWorkspace(
        name: String,
        creatorUserId: Long,
        creatorBirthDate: LocalDate,
        creatorDisplayName: String?,
        session: HttpSession,
    ): Workspace {
        val creator = userRepository.findById(creatorUserId)
            .orElseThrow { AccessDeniedException("Пользователь не найден: $creatorUserId") }

        val workspace = workspaceRepository.save(
            Workspace().apply {
                this.name = name.trim()
                inviteCode = generateUniqueInviteCode()
                // Реквизиты настраиваются после M2 (PLAN §5); MVP-дефолт — телефон СБП.
                paymentMethodType = PaymentMethodType.PHONE_SBP
                // Остальные defaults — из схемы (§4.2 / V2): 500 / 21 / 7 / Europe/Moscow.
            }
        )

        workspaceMemberRepository.save(
            WorkspaceMember().apply {
                workspaceId = workspace.id
                userId = creatorUserId
                displayName = resolveDisplayName(creatorDisplayName, creator.fullName)
                role = WorkspaceMemberRole.ADMIN
                birthDate = creatorBirthDate
                email = creator.email
            }
        )

        // Активация в той же транзакции: users.last_active_workspace_id пишется здесь,
        // ключ сессии ставится в afterCommit (ревью M1.3, MINOR-7 — см. activateWorkspace).
        activateWorkspace(workspace.id!!, creatorUserId, session)
        return workspace
    }

    /**
     * Команды пользователя — только те, где он member (ИЗОЛЯЦИЯ: никаких глобальных
     * выборок; фильтрация через `workspace_members.user_id` → id → findAllById).
     * Сортировка по id — детерминированный порядок для navbar и fallback'а
     * («первый доступный» = ранее созданная).
     */
    fun listWorkspacesForUser(userId: Long): List<Workspace> {
        val workspaceIds = workspaceMemberRepository.findByUserId(userId)
            .mapNotNull { it.workspaceId }
            .distinct()
        if (workspaceIds.isEmpty()) return emptyList()
        return workspaceRepository.findAllById(workspaceIds).sortedBy { it.id }
    }

    /**
     * Активирует workspace как текущий: проверяет членство (чужой → [AccessDeniedException]
     * → 403), пишет дубль в `users.last_active_workspace_id` и ставит ключ сессии.
     *
     * Ключ сессии выставляется в `afterCommit` (ревью M1.3, MINOR-7): до commit'а
     * транзакции сессия не должна узнать о workspace — при rollback ключ не ставится,
     * и [getActiveWorkspace] отработает fallback'ом. Без активной транзакции
     * (прямой вызов вне @Transactional-прокси) ключ ставится сразу.
     */
    @Transactional
    fun activateWorkspace(workspaceId: Long, userId: Long, session: HttpSession) {
        if (!workspaceMemberRepository.existsByWorkspaceIdAndUserId(workspaceId, userId)) {
            throw AccessDeniedException("Нет доступа к workspace $workspaceId")
        }
        userRepository.findById(userId).ifPresent { it.lastActiveWorkspaceId = workspaceId }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() {
                    session.setAttribute(SESSION_ATTR_ACTIVE_WORKSPACE, workspaceId)
                }
            })
        } else {
            session.setAttribute(SESSION_ATTR_ACTIVE_WORKSPACE, workspaceId)
        }
    }

    /**
     * Текущий активный workspace пользователя (для дашборда/navbar).
     *
     * GET-путь БЕЗ записей в БД (ревью M1.3, MINOR-1): только чтение и in-memory
     * починка сессии; синхронизация `users.last_active_workspace_id` остаётся за
     * мутационными путями ([createWorkspace]/[activateWorkspace]) — dangling-поле
     * будет перезаписано при следующей мутации, а до этого ключ сессии даёт корректный
     * fallback на каждом запросе.
     *
     * Порядок: (1) ключ сессии, если валиден (пользователь — member);
     * (2) иначе `users.last_active_workspace_id` (восстановление после логина),
     * если валиден → кладём в сессию;
     * (3) иначе dangling — значение невалидно/отсутствует → подменяем ключ сессии
     * fallback'ом на первый доступный workspace, либо null, если команд нет
     * (дашборд покажет CTA создания).
     */
    @Transactional(readOnly = true)
    fun getActiveWorkspace(userId: Long, session: HttpSession): Workspace? {
        val fromSession = session.getAttribute(SESSION_ATTR_ACTIVE_WORKSPACE) as? Long
        if (fromSession != null && isMember(fromSession, userId)) {
            return workspaceRepository.findById(fromSession).orElse(null)
        }
        // Значение в сессии dangling (removed workspace / ручная правка БД) — убираем.
        session.removeAttribute(SESSION_ATTR_ACTIVE_WORKSPACE)

        val user = userRepository.findById(userId).orElse(null)
        val candidate = user?.lastActiveWorkspaceId
        if (candidate != null && isMember(candidate, userId)) {
            session.setAttribute(SESSION_ATTR_ACTIVE_WORKSPACE, candidate)
            return workspaceRepository.findById(candidate).orElse(null)
        }
        // Dangling last_active_workspace_id (или пользователя нет в БД) → fallback на
        // первый доступный; поле в БД НЕ трогаем (MINOR-1 — GET без записи).
        val first = listWorkspacesForUser(userId).firstOrNull() ?: return null
        session.setAttribute(SESSION_ATTR_ACTIVE_WORKSPACE, first.id!!)
        return first
    }

    /**
     * Количество member'ов команды (для карточки дашборда).
     *
     * Вызывать только для верифицированного workspace: членство проверяется в
     * [getActiveWorkspace]/[activateWorkspace] до вызова; внутри проверки нет
     * (ревью M1.3, MINOR-2). Поэтому метод — internal (виден только модулю).
     */
    internal fun memberCount(workspaceId: Long): Int =
        workspaceMemberRepository.findByWorkspaceId(workspaceId).size

    /**
     * Данные страницы настроек команды: предзаполненная форма + invite-код.
     *
     * Только **ADMIN** workspace (изоляция: не-member / MEMBER → [AccessDeniedException] → 403 —
     * страница настроек не должна рендериться тому, кто не может её сохранять).
     *
     * Реквизиты формы предзаполняются из сущности; телефон проходит через сеттер формы
     * (нормализация — legacy-значение вида `8XXXXXXXXXX` отображается канонично).
     */
    @Transactional(readOnly = true)
    fun getSettings(workspaceId: Long, actorUserId: Long): WorkspaceSettingsData {
        requireAdmin(workspaceId, actorUserId, "Настройки команды доступны только администратору команды")
        val workspace = workspaceRepository.findById(workspaceId)
            .orElseThrow { AccessDeniedException("Workspace $workspaceId не найден") }
        return WorkspaceSettingsData(
            form = WorkspaceSettingsForm(
                name = workspace.name,
                timezone = workspace.timezone,
                askWishDaysBefore = workspace.askWishDaysBefore,
                startFundraisingDaysBefore = workspace.startFundraisingDaysBefore,
                defaultAmount = workspace.defaultAmount,
                defaultTreasurerMemberId = workspace.defaultTreasurerMemberId,
                paymentBank = workspace.paymentBankName,
            ).also { it.paymentAccount = workspace.paymentAccount },
            inviteCode = workspace.inviteCode,
        )
    }

    /**
     * Сохранение настроек команды. Только **ADMIN** workspace (изоляция: не-member / MEMBER /
     * чужой workspace → [AccessDeniedException] → 403).
     *
     * Инварианты (помимо валидаций формы): окно сбора не может быть больше окна вишлиста;
     * treasurer по умолчанию обязан быть членом ЭТОГО workspace; часовой пояс — валидный
     * `ZoneId`. Реквизиты СБП пишутся через сущность — at-rest шифрование обеспечивает
     * [com.birthday.app.common.EncryptedStringConverter]. Способ сбора после сохранения —
     * всегда `PHONE_SBP` (реквизиты команды — только перевод по телефону СБП; legacy-CARD
     * в БД остаётся до первого сохранения настроек и миграет на СБП).
     *
     * @throws IllegalArgumentException нарушены инварианты (защита от прямого вызова сервиса
     *         мимо формы с её кросс-валидациями).
     */
    @Transactional
    fun updateSettings(workspaceId: Long, actorUserId: Long, form: WorkspaceSettingsForm): Workspace {
        requireAdmin(workspaceId, actorUserId, "Настройки команды доступны только администратору команды")
        val workspace = workspaceRepository.findById(workspaceId)
            .orElseThrow { AccessDeniedException("Workspace $workspaceId не найден") }

        val askDays = form.askWishDaysBefore
            ?: throw IllegalArgumentException("Не задано окно запроса вишлиста")
        val fundraisingDays = form.startFundraisingDaysBefore
            ?: throw IllegalArgumentException("Не задано окно старта сбора")
        require(fundraisingDays <= askDays) {
            "Окно сбора ($fundraisingDays дн.) не может быть больше окна вишлиста ($askDays дн.)"
        }
        val amount = form.defaultAmount ?: throw IllegalArgumentException("Не задана сумма взноса по умолчанию")
        val timezone = form.timezone.trim()
        runCatching { ZoneId.of(timezone) }.getOrElse {
            throw IllegalArgumentException("Невалидный часовой пояс: $timezone")
        }
        val treasurerId = form.defaultTreasurerMemberId
        if (treasurerId != null) {
            // Treasurer по умолчанию — член ЭТОГО workspace (изоляция, правило 1 AGENTS.md).
            workspaceMemberRepository.findByWorkspaceIdAndId(workspaceId, treasurerId)
                ?: throw AccessDeniedException("Коллега не найдена в этом workspace")
        }

        workspace.name = form.name.trim()
        workspace.timezone = timezone
        workspace.askWishDaysBefore = askDays
        workspace.startFundraisingDaysBefore = fundraisingDays
        workspace.defaultAmount = amount
        workspace.defaultTreasurerMemberId = treasurerId
        workspace.paymentAccount = form.paymentAccount
        workspace.paymentBankName = form.paymentBank?.trim()?.takeIf { it.isNotEmpty() }
        workspace.paymentMethodType = PaymentMethodType.PHONE_SBP
        return workspace
    }

    /**
     * Ротация invite-кода команды: новый криптостойкий уникальный код (старый перестаёт
     * находится по `findByInviteCode`). Только **ADMIN** workspace (изоляция: не-member /
     * MEMBER → [AccessDeniedException] → 403). Возвращает новый код.
     */
    @Transactional
    fun rotateInviteCode(workspaceId: Long, actorUserId: Long): String {
        requireAdmin(workspaceId, actorUserId, "Ротация invite-кода доступна только администратору команды")
        val workspace = workspaceRepository.findById(workspaceId)
            .orElseThrow { AccessDeniedException("Workspace $workspaceId не найден") }
        workspace.inviteCode = generateUniqueInviteCode()
        return workspace.inviteCode
    }

    /**
     * Передача прав администратора команды. Только **ADMIN** этого workspace (изоляция:
     * не-member / MEMBER → [AccessDeniedException] → 403).
     *
     * Цель — заявленный коллега ([userId] != null) ЭТОГО workspace (изоляция: коллега
     * другой команды не найден по `findByWorkspaceIdAndId` → 403). Цель повышается до ADMIN;
     * при [demoteSelf] actor понижается до MEMBER («передать права и стать участником»).
     *
     * **Гард «последний ADMIN» сохраняется порядком операций:** цель повышается ДО понижения
     * actor'а, поэтому после понижения в команде остаётся хотя бы один ADMIN (цель) — понижение
     * единственного админа «в пустоту» невозможно. Defensive-проверка счётчика ADMIN'ов после
     * понижения откатывает транзакцию в аномальном случае (параллельная замена ролей) —
     * команда никогда не остаётся без администратора. Мульти-ADMIN допустим (повторная передача
     * уже ADMIN'у — no-op повышения + опциональное понижение actor'а).
     *
     * @throws TransferAdminException некорректная цель передачи (незаявленный коллега / сам
     *         себе / после понижения не осталось ADMIN'ов) — контроллер показывает flash-ошибку.
     * @throws AccessDeniedException actor не ADMIN workspace; цель — не member этого workspace.
     */
    @Transactional
    fun transferAdmin(workspaceId: Long, actorUserId: Long, targetMemberId: Long, demoteSelf: Boolean) {
        requireAdmin(workspaceId, actorUserId, "Передача прав доступна только администратору команды")
        val self = workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, actorUserId)
            ?: throw AccessDeniedException("Нет доступа к workspace $workspaceId")
        if (targetMemberId == self.id) {
            throw TransferAdminException("Нельзя передать права самому себе")
        }
        // Изоляция: коллега ДРУГОЙ команды не найден в этом workspace → 403.
        val target = workspaceMemberRepository.findByWorkspaceIdAndId(workspaceId, targetMemberId)
            ?: throw AccessDeniedException("Коллега не найдена в этой команде")
        if (target.userId == null) {
            throw TransferAdminException("Права можно передать только заявленному коллеге с учётной записью")
        }

        // Атомарно в одной транзакции: сначала повышение цели, затем (опционально) понижение себя.
        target.role = WorkspaceMemberRole.ADMIN
        if (demoteSelf) {
            self.role = WorkspaceMemberRole.MEMBER
            // Defensive-гард: после понижения должен остаться хотя бы один ADMIN (по порядку
            // операций он уже есть — цель; проверка страхует от параллельных изменений ролей).
            if (workspaceMemberRepository.countByWorkspaceIdAndRole(workspaceId, WorkspaceMemberRole.ADMIN) == 0L) {
                throw TransferAdminException("В команде должен остаться хотя бы один администратор")
            }
        }
    }

    private fun requireAdmin(workspaceId: Long, actorUserId: Long, message: String) {
        val role = roleInWorkspace(workspaceId, actorUserId)
            ?: throw AccessDeniedException("Нет доступа к workspace $workspaceId")
        if (role != WorkspaceMemberRole.ADMIN) {
            throw AccessDeniedException(message)
        }
    }

    /**
     * Удаляет workspace ВМЕСТЕ со всеми данными команды (M6, PLAN.md §5 M6/§13.12, §4.7
     * каскады): `workspaces → workspace_members → birthday_events → contributions /
     * notification_logs` — `ON DELETE CASCADE` на уровне БД (V2/V3/V5/V6/V7), один DELETE
     * сносит всё дерево. Только **ADMIN** этого workspace (изоляция: не-member / MEMBER →
     * [AccessDeniedException] → 403).
     *
     * `users` НЕ удаляются (решение §13.12 — мультикомандность): учётки остаются, членства
     * снимаются каскадом; `users.last_active_workspace_id`, указывающий на удалённый workspace,
     * чистится ([com.birthday.app.user.repository.UserRepository.clearLastActiveWorkspace]);
     * dangling-ключ сессии активного пользователя подменяется fallback'ом
     * [getActiveWorkspace] при следующем запросе.
     *
     * @throws AccessDeniedException если acting не ADMIN workspace (или не member).
     */
    @Transactional
    fun deleteWorkspace(workspaceId: Long, actorUserId: Long) {
        val role = roleInWorkspace(workspaceId, actorUserId)
            ?: throw AccessDeniedException("Нет доступа к workspace $workspaceId")
        if (role != WorkspaceMemberRole.ADMIN) {
            throw AccessDeniedException("Удаление команды доступно только администратору команды")
        }
        userRepository.clearLastActiveWorkspace(workspaceId)
        workspaceRepository.deleteById(workspaceId)
    }

    /**
     * Роль пользователя в workspace (null — не member). Для дашборда: invite_code
     * рендерится только ADMIN'ам (ревью M1.3, MINOR-6).
     *
     * M2-примечание: когда invite_code станет join-секретом (claim-flow по /invite/{token}),
     * оценить ротацию invite_code (перевыпуск) и строгий role-gating на всех экранах.
     */
    fun roleInWorkspace(workspaceId: Long, userId: Long): WorkspaceMemberRole? =
        workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, userId)?.role

    /**
     * Id записи member'а пользователя в workspace (null — не member). Для UI: исключение
     * самого себя из кандидатов передачи прав администратора.
     */
    fun findMemberId(workspaceId: Long, userId: Long): Long? =
        workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, userId)?.id

    private fun isMember(workspaceId: Long, userId: Long): Boolean =
        workspaceMemberRepository.existsByWorkspaceIdAndUserId(workspaceId, userId)

    private fun resolveDisplayName(creatorDisplayName: String?, userFullName: String?): String =
        creatorDisplayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: userFullName?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_CREATOR_DISPLAY_NAME

    /**
     * Уникальный invite_code: 16 криптостойких байт → Base64-url без padding (22 символа,
     * ≥16 символов по заданию). Коллизию отсекаем prelim-проверкой [existsByInviteCode]
     * с retry; финальный guard — UNIQUE-констрейнт БД (§4.2). 128 бит коллизию фактически
     * исключают, поэтому retry-цикл ограничен [MAX_INVITE_CODE_ATTEMPTS].
     *
     * M2-примечание (ревью M1.3, MINOR-6): сейчас код показывается только ADMIN'ам
     * (role-gating в dashboard.html); когда invite_code станет join-секретом — оценить
     * ротацию (перевыпуск) и строгий gating на всех экранах.
     */
    private fun generateUniqueInviteCode(): String {
        repeat(MAX_INVITE_CODE_ATTEMPTS) {
            val bytes = ByteArray(INVITE_CODE_BYTES)
            secureRandom.nextBytes(bytes)
            val code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            if (!workspaceRepository.existsByInviteCode(code)) return code
        }
        // Достижимо лишь при astronomically малой вероятности коллизий 128-бит токенов.
        throw IllegalStateException("Не удалось сгенерировать уникальный invite_code")
    }

    companion object {
        /** Ключ сессии активного workspace (решение §13.6). */
        const val SESSION_ATTR_ACTIVE_WORKSPACE = "ACTIVE_WORKSPACE_ID"

        /** Дефолтное отображаемое имя создателя, когда имя нигде не задано. */
        const val DEFAULT_CREATOR_DISPLAY_NAME = "Создатель команды"

        /** Байты invite_code: 16 байт = 128 бит (правило 4 AGENTS.md — ≥128 бит). */
        private const val INVITE_CODE_BYTES = 16

        private const val MAX_INVITE_CODE_ATTEMPTS = 10

        private val secureRandom = SecureRandom()
    }
}
