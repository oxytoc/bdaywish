package com.birthday.app.colleague.dto

/**
 * Минимальный view колеги для select'ов: id + отображаемое имя — без email,
 * токенов и ролей. Соглашение AGENTS.md (DTO для внешних интерфейсов); полная замена JPA-сущностей
 * в моделях шаблонов — аудит, новые экраны не вводят новых утечек.
 *
 * Используется в нейтральном блоке назначения treasurer'а ADMIN-имениннику —
 * [com.birthday.app.birthday.dto.OwnTreasurerBlock.candidates].
 */
data class MemberOption(
    val id: Long,
    val displayName: String,
)