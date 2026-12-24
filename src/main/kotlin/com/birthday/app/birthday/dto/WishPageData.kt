package com.birthday.app.birthday.dto

import com.birthday.app.birthday.model.WishType
import java.time.LocalDate

/**
 * Данные публичной вишлист-страницы `/wish/{token}` (PLAN.md §5 M3).
 *
 * **Anti-spoiler путь (a)** (§7, правило 2 AGENTS.md): DTO намеренно содержит ТОЛЬКО имя
 * именинника, дату события и состояние формы (предзаполнение при редактировании + openness) —
 * treasurer, взносы, настройки workspace и magic_token структурно не попадут в модель страницы.
 * Возвращается [com.birthday.app.birthday.service.EventService.getWishPageData];
 * невалидный/истёкший токен → `InvalidWishTokenException` (исключение, а не DTO).
 */
data class WishPageData(
    val birthdayMemberName: String,
    val eventDate: LocalDate,
    /** Сохранённый тип вишлиста (предзаполнение radio при повторном редактировании). */
    val wishType: WishType?,
    /** Сохранённый текст пожелания (предзаполнение textarea). */
    val wishText: String?,
    /** Форма открыта: статус ∈ {WISH_REQUESTED, WISH_RECEIVED} (решение M3). */
    val formOpen: Boolean,
)