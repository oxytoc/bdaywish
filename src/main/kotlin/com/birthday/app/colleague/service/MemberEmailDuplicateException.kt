package com.birthday.app.colleague.service

/**
 * Email уже занят другим коллегой в той же workspace — контроллер превращает это в ошибку
 * поля `email` формы (дубль в пределах команды, PLAN.md §5 M2). Уникальность email глобальная
 * не требуется: один и тот же рабочий email может состоять в нескольких командах (каждая
 * workspace'а — отдельный tenant); дубликат проверяется в пределах workspace.
 */
class MemberEmailDuplicateException : RuntimeException("Этот email уже в команде")
