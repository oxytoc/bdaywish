package com.birthday.app.birthday.scheduler

/**
 * Счётчики одного прогона обработки команды ([BirthdayWorkspaceProcessor.processWorkspace]) —
 * для flash-сообщения ручной синхронизации («Создано событий: N; сборов запущено: M;
 * пропущено (нет treasurer): K»).
 *
 * Кроном результат игнорируется (поведение крона не меняется); ручная синхронизация
 * ([WorkspaceSyncService]) показывает счётчики админу. Счётчики — ЗА ЭТОТ прогон:
 * - [createdEvents] — события, созданные в этом прогоне (уже существовавшие не считаются);
 * - [fundraisingStarted] — события, перешедшие в FUNDRAISING в этом прогоне;
 * - [skippedNoTreasurer] — события, для которых сбор не запущен из-за отсутствия treasurer'а
 *   (остались в WISH_*; переход не выполнен).
 */
data class WorkspaceProcessResult(
    val createdEvents: Int = 0,
    val fundraisingStarted: Int = 0,
    val skippedNoTreasurer: Int = 0,
)
