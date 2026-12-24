package com.birthday.app.birthday.service

/**
 * Magic-токен вишлист-формы недействителен: не найден по `/wish/{token}` либо истёк TTL
 * (`magic_token_expires_at`, обязательный — §7, правило 4 AGENTS.md). Одноразового сообщения
 * для обеих причин — без уточнений (паттерн [com.birthday.app.colleague.service.InvalidInviteException]).
 */
class InvalidWishTokenException : RuntimeException("Ссылка недействительна или устарела")