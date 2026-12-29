package com.birthday.app.tenant.service

/**
 * Email участника уже занят в команде — проигравший гонки двух одновременных присоединений
 * с одним email (prelim-проверка `existsByWorkspaceIdAndEmail` прошла, но частичный
 * уникальный индекс `(workspace_id, email)` отклонил INSERT).
 *
 * Бросается ИЗ-ПОД `@Transactional` — как [com.birthday.app.colleague.service.MemberEmailDuplicateException]:
 * транзакция откатывается штатно, контроллер превращает исключение в дружелюбное сообщение формы.
 * Возвращать результат из-под транзакции здесь нельзя: проигравший INSERT помечает общую
 * транзакцию rollback-only, и «нормальный» return привёл бы к `UnexpectedRollbackException` (500).
 */
class WorkspaceJoinEmailTakenException : RuntimeException("В команде уже есть участник с таким email")
