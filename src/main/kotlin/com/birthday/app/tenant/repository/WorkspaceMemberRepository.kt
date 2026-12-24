package com.birthday.app.tenant.repository

import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query

/**
 * Репозиторий коллег в команде (PLAN.md §4.3).
 * Все finders обязательным образом фильтруют по workspaceId — изоляция мультитенантности
 * на уровне репозиториев (AGENTS.md, правило 1; RLS не используем).
 */
interface WorkspaceMemberRepository : JpaRepository<WorkspaceMember, Long> {

    fun findByWorkspaceId(workspaceId: Long): List<WorkspaceMember>

    fun findByInviteToken(inviteToken: String): WorkspaceMember?

    /**
     * Тот же поиск по [findByInviteToken], но с pessimistic-локом строки (`SELECT ... FOR UPDATE`).
     * Использовать ТОЛЬКО внутри активной транзакции (@Transactional сервиса): сериализует
     * параллельные claim'ы одного токена — второй ждёт коммита первого и видит погашенный токен
     * (MINOR-3 ревью M2: гонка «оба создают User» отсечена; публичный GET-просмотр продолжает
     * использовать [findByInviteToken] без лока — лок вне транзакции падает).
     */
    @Query("SELECT m FROM WorkspaceMember m WHERE m.inviteToken = :inviteToken")
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findByInviteTokenForUpdate(inviteToken: String): WorkspaceMember?

    /** Prelim-проверка коллизии invite_token при генерации (финальный guard — UNIQUE в БД). */
    fun existsByInviteToken(inviteToken: String): Boolean

    /** Количество member'ов определённой роли в workspace (гард «последний ADMIN», MINOR-8). */
    fun countByWorkspaceIdAndRole(workspaceId: Long, role: WorkspaceMemberRole): Long

    /** Коллега по id В ТОМУ workspace (изоляция: чужой member → не найден → 403). */
    fun findByWorkspaceIdAndId(workspaceId: Long, id: Long): WorkspaceMember?

    fun findByUserId(userId: Long): List<WorkspaceMember>

    fun existsByWorkspaceIdAndEmail(workspaceId: Long, email: String): Boolean

    /** Проверка членства для активации workspace (изоляция: чужой workspace → 403). */
    fun existsByWorkspaceIdAndUserId(workspaceId: Long, userId: Long): Boolean

    /** Запись member'а для проверки роли (дашборд: invite_code только ADMIN, MINOR-6). */
    fun findByWorkspaceIdAndUserId(workspaceId: Long, userId: Long): WorkspaceMember?
}