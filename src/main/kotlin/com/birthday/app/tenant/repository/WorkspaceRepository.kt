package com.birthday.app.tenant.repository

import com.birthday.app.tenant.model.Workspace
import org.springframework.data.jpa.repository.JpaRepository

/**
 * Репозиторий команд (PLAN.md §4.2).
 * Минимальный finder под M1.1–M1.2 (join по invite-коду); остальное добавят
 * следующие подпункты плана.
 */
interface WorkspaceRepository : JpaRepository<Workspace, Long> {

    fun findByInviteCode(inviteCode: String): Workspace?
}