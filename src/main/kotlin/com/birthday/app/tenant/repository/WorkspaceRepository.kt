package com.birthday.app.tenant.repository

import com.birthday.app.tenant.model.Workspace
import org.springframework.data.jpa.repository.JpaRepository

/**
 * Репозиторий команд (PLAN.md §4.2).
 *
 * ИЗОЛЯЦИЯ (правило 1 AGENTS.md, §13.8 — без RLS): выборки в UI идут только через
 * membership текущего пользователя (WorkspaceService.listWorkspacesForUser фильтрует
 * по workspace_members.user_id); глобальные findAll по данным workspace не используем.
 */
interface WorkspaceRepository : JpaRepository<Workspace, Long> {

    fun findByInviteCode(inviteCode: String): Workspace?

    /** Prelim-проверка коллизии invite_code при генерации (финальный guard — UNIQUE в БД). */
    fun existsByInviteCode(inviteCode: String): Boolean
}