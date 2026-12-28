package com.birthday.app.birthday.service

/**
 * Вишлист-токен погашен (§13.15, M7.3): вишлист уже сохранён, ссылка больше не действует —
 * повторный GET/POST по токену закрывает форму («Пожелание уже сохранено. Ссылка больше не
 * действует») вместо редактирования. Изменение пожелания — по новой ссылке: self-service
 * «Запросить новую ссылку» (`POST /wish/{token}/request-new`) или admin-перевыпуск
 * ([com.birthday.app.birthday.service.EventService.resendWishLink]): новый magic_token + TTL,
 * `magic_token_consumed_at` → NULL.
 *
 * Бросается [com.birthday.app.birthday.service.EventService.saveWish] только когда статус
 * формы ещё открыт (WISH_RECEIVED) и токен погашен: для закрытых статусов
 * (UPCOMING/FUNDRAISING/COMPLETED) приоритет у [WishFormClosedException] — проверка статуса
 * в saveWish идёт раньше проверки consumed.
 */
class WishTokenConsumedException : RuntimeException("Пожелание уже сохранено. Ссылка больше не действует")
