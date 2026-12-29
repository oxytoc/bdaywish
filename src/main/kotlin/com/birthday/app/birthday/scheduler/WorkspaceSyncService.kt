package com.birthday.app.birthday.scheduler

import com.birthday.app.config.PgAdvisoryLock
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.tenant.service.WorkspaceService
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Ручная синхронизация дней рождения команды (кнопка на странице настроек команды).
 *
 * Запускает ту же обработку, что и ежечасный cron ([BirthdayWorkspaceProcessor.processWorkspace]),
 * но для ОДНОЙ команды: `localToday` вычисляется в часовом поясе команды (та же формула,
 * что у крона), весь прогон — под ТЕМ ЖЕ advisory-локом ([PgAdvisoryLock.CRON_LOCK_KEY]).
 *
 * **Семантика лока — try-lock (без блокировки потока):** если лок занят (крон на другом
 * инстансе или другая ручная синхронизация), прогон пропускается и возвращается
 * [WorkspaceSyncResult.Status.BUSY] — вызывающий показывает «Синхронизация уже идет,
 * подождите»; параллельный прогон той же команды исключён (двойной обработки нет).
 *
 * **Rate-limit:** не чаще одного прогона в минуту на команду ([SyncRateLimiter]) — защита
 * от случайного двойного клика и спама напоминаний (серия PAYMENT_REMINDER инкрементит
 * remind_no на каждом прогоне).
 *
 * **Права:** только ADMIN этой команды (изоляция — [WorkspaceService.roleInWorkspace]:
 * не-member / MEMBER → [AccessDeniedException] → 403; rate-limit-consuming запросов
 * от не-админов не происходит — проверка прав идёт первой).
 */
@Service
class WorkspaceSyncService(
    private val workspaceRepository: WorkspaceRepository,
    private val workspaceService: WorkspaceService,
    private val processor: BirthdayWorkspaceProcessor,
    private val advisoryLock: PgAdvisoryLock,
    private val syncRateLimiter: SyncRateLimiter,
    private val clock: Clock,
) {

    /**
     * Синхронизирует команду [workspaceId] на текущую локальную дату её часового пояса.
     *
     * @throws AccessDeniedException вызывающий не ADMIN команды (или не member — 403).
     */
    fun syncWorkspace(workspaceId: Long, actorUserId: Long): WorkspaceSyncResult {
        val role = workspaceService.roleInWorkspace(workspaceId, actorUserId)
            ?: throw AccessDeniedException("Нет доступа к workspace $workspaceId")
        if (role != WorkspaceMemberRole.ADMIN) {
            throw AccessDeniedException("Синхронизация команды доступна только администратору команды")
        }

        if (!syncRateLimiter.tryAcquire(workspaceId)) {
            return WorkspaceSyncResult.rateLimited()
        }

        val workspace = workspaceRepository.findById(workspaceId)
            .orElseThrow { AccessDeniedException("Workspace $workspaceId не найден") }

        // localToday — в TZ команды (формула крона); невалидная TZ → дружелюбная ошибка
        // (крон такую команду пропускает с warn-логом, ручная синхронизация показывает причину админу).
        val localToday = try {
            ZonedDateTime.ofInstant(clock.instant(), ZoneId.of(workspace.timezone)).toLocalDate()
        } catch (e: Exception) {
            return WorkspaceSyncResult.error("Некорректный часовой пояс команды: ${workspace.timezone}")
        }

        val processResult = advisoryLock.withTryLock(PgAdvisoryLock.CRON_LOCK_KEY) {
            processor.processWorkspace(workspace, localToday)
        } ?: return WorkspaceSyncResult.busy()

        return WorkspaceSyncResult.success(
            createdEvents = processResult.createdEvents,
            fundraisingStarted = processResult.fundraisingStarted,
            skippedNoTreasurer = processResult.skippedNoTreasurer,
        )
    }
}
