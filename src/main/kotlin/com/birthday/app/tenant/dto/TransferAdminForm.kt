package com.birthday.app.tenant.dto

import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive

/**
 * Форма передачи прав администратора команды (`/workspaces/{id}/transfer-admin`) — только ADMIN.
 *
 * [targetMemberId] — коллега этого workspace, повышаемый до ADMIN; должен быть заявлен
 * (`userId != null`) и не совпадать с.actor'ом — проверки в
 * [com.birthday.app.tenant.service.WorkspaceService.transferAdmin].
 * [demoteSelf] — «передать права и стать участником»: понижение actor'а до MEMBER после
 * повышения цели (гард «последний ADMIN» сохраняется порядком операций — цель уже ADMIN
 * к моменту понижения actor'а).
 */
data class TransferAdminForm(

    @field:NotNull(message = "Выберите коллегу, которому передаёте права")
    @field:Positive(message = "Идентификатор коллеги должен быть положительным числом")
    var targetMemberId: Long? = null,

    /** Понизить себя до MEMBER («передать права и стать участником»). */
    var demoteSelf: Boolean = false,
)
