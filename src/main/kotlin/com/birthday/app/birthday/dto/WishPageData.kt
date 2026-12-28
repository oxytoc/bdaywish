package com.birthday.app.birthday.dto

import com.birthday.app.birthday.model.WishType
import java.time.LocalDate

/**
 * Данные публичной вишлист-страницы `/wish/{token}` (PLAN.md §5 M3).
 *
 * **Anti-spoiler путь (a)** (§7, правило 2 AGENTS.md): DTO намеренно содержит ТОЛЬКО имя
 * именинника, дату события и состояние формы (предзаполнение при редактировании + openness +
 * consumed-флаг одноразового токена, §13.15/M7.3) — treasurer, взносы, настройки workspace
 * и magic_token структурно не попадут в модель страницы. Возвращается
 * [com.birthday.app.birthday.service.EventService.getWishPageData];
 * невалидный/истёкший токен → `InvalidWishTokenException` (исключение, а не DTO).
 */
data class WishPageData(
    val birthdayMemberName: String,
    val eventDate: LocalDate,
    /** Сохранённый тип вишлиста (предзаполнение radio при повторном редактировании). */
    val wishType: WishType?,
    /** Сохранённый текст пожелания (предзаполнение textarea). */
    val wishText: String?,
    /** Форма открыта: статус ∈ {WISH_REQUESTED, WISH_RECEIVED} И токен не погашен (§13.15, M7.3). */
    val formOpen: Boolean,
    /**
     * Вишлист сохранён, токен погашен (§13.15, M7.3) И событие ещё в WISH_RECEIVED — форма
     * закрыта, именинник может запросить новую ссылку (self-service-перевыпуск). FALSE, если
     * событие уже вышло из WISH_RECEIVED (FUNDRAISING/COMPLETED — форма закрыта СТАТУСОМ,
     * перевыпуск бессмысленен) либо токен не погашен (UPCOMING — опрос ещё не начат).
     */
    val consumed: Boolean,
    /**
     * §13.16 (M7.4): имя именинника для баннера «чужой сессии» — заполняется, если запрос
     * аутентифицирован и пользователь НЕ привязан к имениннику события. null — аноним, своя
     * сессия либо член не идентифицируется (баннер не рендерится). Спойлеров не добавляет:
     * это displayName именинника (та же величина, что [birthdayMemberName]).
     */
    val foreignSessionMemberName: String? = null,
)
