package com.birthday.app.birthday.service

/**
 * Приём вишлиста закрыт: статус события не входит в `{WISH_REQUESTED, WISH_RECEIVED}`
 * (UPCOMING — опрос ещё не начат; FUNDRAISING/COMPLETED — сбор уже идёт / событие завершено;
 * решение M3: редактирование вишлиста разрешено только до FUNDRAISING).
 */
class WishFormClosedException : RuntimeException("Приём пожеланий закрыт")