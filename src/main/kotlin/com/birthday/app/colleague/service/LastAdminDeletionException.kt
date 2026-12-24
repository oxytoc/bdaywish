package com.birthday.app.colleague.service

/**
 * Попытка удалить единственного ADMIN'а workspace (самого себя) — workspace стал бы
 * необслуживаемым: все requireAdmin → 403, назначить нового админа некому (MINOR-8 ревью M2).
 * Самоудаление разрешено, если в workspace остаются другие ADMIN'ы; удаление другого
 * ADMIN'а разрешено всегда (проверяется в [MemberService.deleteMember]).
 *
 * Контроллер превращает её в flash-ошибку на странице списка коллег (паттерн
 * [MemberEmailDuplicateException] — бизнес-ошибка, не AccessDenied).
 */
class LastAdminDeletionException : RuntimeException("Нельзя удалить единственного администратора команды")