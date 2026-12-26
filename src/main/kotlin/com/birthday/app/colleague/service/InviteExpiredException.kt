package com.birthday.app.colleague.service

/**
 * Инвайт-токен истёк по TTL (`invite_token_expires_at` < now, M6, PLAN.md §5 M6/§13.13, V9).
 *
 * Подкласс [InvalidInviteException] — существующие catch-блоки continue работают, но контроллер
 * ловит его ПЕРЕД базовым классом и показывает понятное сообщение «Приглашение истекло,
 * попросите администратора отправить заново» (задача M6: истёкший токен → понятное сообщение,
 * а не общее «не найден или устарел»). User-enumeration не раскрывает: токен — секрет,
 * сообщение получает только держатель истёкшей ссылки.
 */
class InviteExpiredException :
    InvalidInviteException() {
    override val message: String = "Приглашение истекло, попросите администратора отправить заново"
}
