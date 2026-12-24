package com.birthday.app.birthday.service

/**
 * Недопустимый переход статусного события (§13.2). Для M3: ручной запрос вишлиста
 * (UPCOMING → WISH_REQUESTED) возможен только из UPCOMING; повторный/преждевременный
 * переход → это исключение (контроллер показывает flash-ошибку на списке событий).
 */
class InvalidEventTransitionException(message: String) : RuntimeException(message)