package com.birthday.app.birthday.scheduler

/**
 * Результат ручной синхронизации команды ([WorkspaceSyncService.syncWorkspace]) — для
 * flash-сообщения на странице настроек команды.
 *
 * - [Status.SUCCESS] — прогон выполнен; счётчики для сообщения «Создано событий: N;
 *   сборов запущено: M; пропущено (нет treasurer): K»;
 * - [Status.BUSY] — advisory-лок занят другим прогоном (крон или другая ручная синхронизация):
 *   вызывающий показывает «Синхронизация уже идет, подождите» (без блокировки потока);
 * - [Status.RATE_LIMITED] — для команды уже был прогон меньше минуты назад
 *   ([SyncRateLimiter]);
 * - [Status.ERROR] — прогон не запущен (например, невалидный часовой пояс команды);
 *   причина в [message].
 */
data class WorkspaceSyncResult(
    val status: Status,
    val createdEvents: Int = 0,
    val fundraisingStarted: Int = 0,
    val skippedNoTreasurer: Int = 0,
    val message: String? = null,
) {
    enum class Status { SUCCESS, BUSY, RATE_LIMITED, ERROR }

    companion object {
        fun success(createdEvents: Int, fundraisingStarted: Int, skippedNoTreasurer: Int) =
            WorkspaceSyncResult(Status.SUCCESS, createdEvents, fundraisingStarted, skippedNoTreasurer)

        fun busy() = WorkspaceSyncResult(Status.BUSY)

        fun rateLimited() = WorkspaceSyncResult(Status.RATE_LIMITED)

        fun error(message: String) = WorkspaceSyncResult(Status.ERROR, message = message)
    }
}
