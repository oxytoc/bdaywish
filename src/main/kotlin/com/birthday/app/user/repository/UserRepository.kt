package com.birthday.app.user.repository

import com.birthday.app.user.model.User
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

/**
 * Репозиторий учётных записей (PLAN.md §4.1).
 * Минимальный набор finder-методов под M1.2 (регистрация/вход); остальное добавят
 * следующие подпункты плана.
 */
interface UserRepository : JpaRepository<User, Long> {

    fun findByEmail(email: String): User?

    fun existsByEmail(email: String): Boolean

    /**
     * Clears `last_active_workspace_id` for all users pointing to the given workspace
     * (M6: workspace deletion — hygiene). Dangling values are also handled by
     * [com.birthday.app.tenant.service.WorkspaceService.getActiveWorkspace] fallback
     * (session key replacement), but this prevents stale values from accumulating.
     *
     * Called within the transaction of `WorkspaceService.deleteWorkspace`.
     */
    @Modifying
    @Query("UPDATE User u SET u.lastActiveWorkspaceId = null WHERE u.lastActiveWorkspaceId = :workspaceId")
    fun clearLastActiveWorkspace(@Param("workspaceId") workspaceId: Long): Int
}
