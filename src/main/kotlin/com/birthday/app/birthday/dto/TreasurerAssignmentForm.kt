package com.birthday.app.birthday.dto

import jakarta.validation.constraints.NotNull

/**
 * Форма нейтрального назначения treasurer'а (PLAN.md §5 M7.1, §13.14):
 * POST `/workspaces/{id}/events/{eid}/treasurer` — только ADMIN (в т.ч. ADMIN-именинник для
 * своего события; детали события при этом НЕ раскрываются — anti-spoiler (b) сохраняется:
 * [com.birthday.app.birthday.service.EventService.getEventDetail] для своего активного
 * события по-прежнему 403).
 *
 * Валидация формы: treasurer обязателен (пустой select → ошибка). Членство кандидата в
 * workspace, гард «именинник ≠ treasurer» и изоляцию события проверяет сервис
 * ([com.birthday.app.birthday.service.EventService.assignTreasurer]).
 */
data class TreasurerAssignmentForm(
    @field:NotNull(message = "Выберите ответственного за сбор")
    var treasurerMemberId: Long? = null,
)