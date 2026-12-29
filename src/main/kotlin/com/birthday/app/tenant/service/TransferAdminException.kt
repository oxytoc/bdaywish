package com.birthday.app.tenant.service

/**
 * Бизнес-ошибка передачи прав администратора команды (не AccessDenied): некорректная цель —
 * незаявленный коллега (без учётной записи), передача самому себе либо (defensive-гард)
 * после понижения себя в команде не осталось ни одного ADMIN.
 *
 * Контроллер превращает её в flash-ошибку на странице настроек команды (паттерн
 * [com.birthday.app.colleague.service.LastAdminDeletionException] — бизнес-ошибка,
 * не ошибка доступа).
 */
class TransferAdminException(message: String) : RuntimeException(message)
