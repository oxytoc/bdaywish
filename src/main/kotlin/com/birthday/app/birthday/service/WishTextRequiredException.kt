package com.birthday.app.birthday.service

/**
 * Для `wish_type = GIFT` текст пожелания (описание подарка или ссылка на вишлист) обязателен
 * (решение M3: wish_text обязателен при GIFT, опционален при MONEY). Контроллер превращает
 * это в ошибку формы HTMX-фрагмента `/wish/{token}`.
 */
class WishTextRequiredException : RuntimeException("Опишите подарок или укажите ссылку")