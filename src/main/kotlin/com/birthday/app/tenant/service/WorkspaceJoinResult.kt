package com.birthday.app.tenant.service

/**
 * Результат попытки присоединиться к команде по invite-коду — для flash/перерисовки формы
 * в контроллере (без исключений на ожидаемые бизнес-случаи).
 *
 * - [Status.JOINED] — участник создан; [workspaceName] для сообщения «Вы присоединились
 *   к команде {name}»;
 * - [Status.CODE_NOT_FOUND] — команды с таким кодом нет (одинаковый ответ на «нет кода»
 *   и на пустой код — без раскрытия, какие коды существуют);
 * - [Status.ALREADY_MEMBER] — пользователь уже участник этой команды;
 * - [Status.EMAIL_TAKEN] — в команде уже есть участник с email пользователя (prelim-проверка
 *   `existsByWorkspaceIdAndEmail`). Гонку двух одновременных присоединений закрывает финальный
 *   guard — частичный уникальный индекс `(workspace_id, email)`: проигравший INSERT бросает
 *   [WorkspaceJoinEmailTakenException] ИЗ-ПОД транзакции, и контроллер рисует то же сообщение
 *   (возврат результата из-под транзакции здесь невозможен — транзакция уже rollback-only);
 * - [Status.RATE_LIMITED] — исчерпан лимит попыток для пользователя
 *   ([JoinRateLimiter]); вызывающий показывает дружелюбное сообщение, не ошибку.
 */
data class WorkspaceJoinResult(
    val status: Status,
    val workspaceName: String? = null,
) {
    enum class Status { JOINED, CODE_NOT_FOUND, ALREADY_MEMBER, EMAIL_TAKEN, RATE_LIMITED }

    companion object {
        fun joined(workspaceName: String) = WorkspaceJoinResult(Status.JOINED, workspaceName)

        fun codeNotFound() = WorkspaceJoinResult(Status.CODE_NOT_FOUND)

        fun alreadyMember() = WorkspaceJoinResult(Status.ALREADY_MEMBER)

        fun emailTaken() = WorkspaceJoinResult(Status.EMAIL_TAKEN)

        fun rateLimited() = WorkspaceJoinResult(Status.RATE_LIMITED)
    }
}
