package com.birthday.app.admin.service

import com.birthday.app.admin.dto.AdminOverview
import com.birthday.app.admin.dto.SettingsAuditEntry
import com.birthday.app.admin.repository.AppSettingRepository
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.repository.UserRepository
import org.springframework.stereotype.Service

/**
 * Обзор админ-панели (`/admin`): счётчики сущностей, эффективные статусы интеграций,
 * последние ошибки доставки и аудит изменений настроек.
 *
 * Статусы интеграций — ЭФФЕКТИВНЫЕ (БД перекрывает env —
 * [IntegrationSettingsService.email]/[vk]): обзор показывает то, что реально применяется
 * к отправке сейчас, а не «сырые» env-значения. Аудит — только ключ/когда/кем
 * ([SettingsAuditEntry]); значения настроек (включая не-секреты) на обзоре не рендерятся.
 */
@Service
class AdminOverviewService(
    private val userRepository: UserRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val birthdayEventRepository: BirthdayEventRepository,
    private val contributionRepository: ContributionRepository,
    private val settingsService: IntegrationSettingsService,
    private val journalService: NotificationJournalService,
    private val appSettingRepository: AppSettingRepository,
) {

    fun overview(): AdminOverview {
        val email = settingsService.email()
        val vk = settingsService.vk()
        return AdminOverview(
            userCount = userRepository.count(),
            workspaceCount = workspaceRepository.count(),
            eventCount = birthdayEventRepository.count(),
            contributionCount = contributionRepository.count(),
            emailProvider = email.provider,
            emailFrom = email.from.ifBlank { email.username },
            vkConfigured = vk.token.isNotBlank(),
            vkApiVersion = vk.apiVersion,
            recentErrors = journalService.recentErrors(),
            settingsAudit = appSettingRepository.findTop10ByOrderByUpdatedAtDesc().map {
                SettingsAuditEntry(key = it.key, updatedAt = it.updatedAt, updatedBy = it.updatedBy)
            },
        )
    }
}
