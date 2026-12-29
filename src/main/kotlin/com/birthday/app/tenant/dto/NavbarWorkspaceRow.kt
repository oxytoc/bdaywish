package com.birthday.app.tenant.dto

/**
 * Строка navbar-переключателя команд: только id и имя команды.
 *
 * View-DTO вместо JPA-сущности [com.birthday.app.tenant.model.Workspace]: модель страницы
 * не должна содержать лишнего (в сущности — inviteCode и расшифрованные реквизиты, которые
 * navbar не рендерит). Дашборд получает реквизиты активной команды собственным атрибутом
 * (`activeWorkspaceData`), а не через navbar-модель.
 */
data class NavbarWorkspaceRow(
    val id: Long,
    val name: String,
)
