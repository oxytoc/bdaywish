package com.birthday.app.tenant.model

/**
 * Роль участника команды — нативный PG enum `workspace_member_role` (V3, PLAN.md §4.3).
 * Метки ВЕРХНИМ регистром — как в pg_enum.
 */
enum class WorkspaceMemberRole {
    ADMIN,
    MEMBER,
}