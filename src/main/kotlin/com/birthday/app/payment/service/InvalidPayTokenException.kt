package com.birthday.app.payment.service

/**
 * payment_token страницы `/pay/{token}` не найден (паттерн [com.birthday.app.colleague.service.InvalidInviteException]
 * и [com.birthday.app.birthday.service.InvalidWishTokenException]): единое сообщение для публичной
 * страницы — без уточнений, чтобы не раскрывать существование взноса перебором токенов (§7).
 */
class InvalidPayTokenException : RuntimeException("Ссылка недействительна")