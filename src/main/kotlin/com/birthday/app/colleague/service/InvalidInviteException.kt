package com.birthday.app.colleague.service

/**
 * Инвайт-токен недействителен: не найден по `/invite/{token}`, уже погашен (claim состоялся,
 * `invite_token=null`) или member уже активирован (`user_id != null`). Одноразовость токена —
 * повторное использование ведёт к этому исключению (наружу сообщение одинаковое для всех
 * причин — без уточнений, PLAN §7).
 *
 * `open` — подкласс [InviteExpiredException] (истёкший TTL, M6) ловится контроллером отдельно
 * для понятного сообщения; остальные catch-блоки продолжают работать с базовым классом.
 */
open class InvalidInviteException : RuntimeException("Инвайт не найден или устарел")
