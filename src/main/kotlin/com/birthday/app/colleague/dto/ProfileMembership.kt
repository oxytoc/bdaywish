package com.birthday.app.colleague.dto

import com.birthday.app.tenant.model.WorkspaceMemberRole

/**
 * Строка «мои членства» на экране профиля (PLAN.md §5 M2): команда + роль пользователя в ней.
 * Простой view-DTO, чтобы не «свечать» JPA-сущности наружу (соглашение AGENTS.md).
 */
data class ProfileMembership(
    val workspaceId: Long,
    val workspaceName: String,
    val role: WorkspaceMemberRole,
)
