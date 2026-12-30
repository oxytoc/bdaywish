package com.birthday.app.birthday.service

/**
 * Невозможно запросить новую ссылку вишлиста: токен НЕ погашен — форма ещё
 * открыта и ссылка действует, перевыпуск лишь аннулировал бы живую ссылку именинника.
 *
 * Defensive-гейт публичного `POST /wish/{token}/request-new` (self-service-кнопка
 * «Запросить новую ссылку» рендерится только на закрытой/consumed-форме): crafted-запрос
 * с активным токеном отклоняется. не-погашенного токена новая ссылка отправляет админ
 * ([com.birthday.app.birthday.service.EventService.resendWishLink] — статус WISH_*).
 */
class WishLinkResendException : RuntimeException("Ссылка действует — запрашивать новую не нужно")
