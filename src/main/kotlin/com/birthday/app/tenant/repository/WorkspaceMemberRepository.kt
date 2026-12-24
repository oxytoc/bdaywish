package com.birthday.app.tenant.repository

import com.birthday.app.tenant.model.WorkspaceMember
import org.springframework.data.jpa.repository.JpaRepository

/**
 * Репозиторий коллег в команде (PLAN.md §4.3).
 * Все finders обязательным образом фильтруют по workspaceId — изоляция мультитенантности
 * на уровне репозиториев (AGENTS.md, правило 1; RLS не используем).
 */
interface WorkspaceMemberRepository : JpaRepository<WorkspaceMember, Long> {

    fun findByWorkspaceId(workspaceId: Long): List<WorkspaceMember>

    fun findByInviteToken(inviteToken: String): WorkspaceMember?

    fun findByUserId(userId: Long): List<WorkspaceMember>

    fun existsByWorkspaceIdAndEmail(workspaceId: Long, email: String): Boolean

    /** Проверка членства для активации workspace (изоляция: чужой workspace → 403). */
    fun existsByWorkspaceIdAndUserId(workspaceId: Long, userId: Long): Boolean

    /** Запись member'а для проверки роли (дашборд: invite_code только ADMIN, MINOR-6). */
    fun findByWorkspaceIdAndUserId(workspaceId: Long, userId: Long): WorkspaceMember?
}