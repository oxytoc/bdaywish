package com.birthday.app.admin.repository

import com.birthday.app.admin.model.AppSetting
import org.springframework.data.jpa.repository.JpaRepository

/**
 * Репозиторий настроек приложения (`app_settings`). Доступ к настройкам — через
 * [com.birthday.app.admin.service.IntegrationSettingsService] /
 * [com.birthday.app.admin.service.SchedulerSettingsService] (резолв «DB → env»,
 * шифрование секретов, аудит updated_at/updated_by); напрямую репозиторий используется
 * сервисами и тестами.
 */
interface AppSettingRepository : JpaRepository<AppSetting, String> {

    /**
     * Последние изменения настроек — блок аудита на обзоре `/admin` (ключ/когда/кем,
     * БЕЗ значений: значения секретов в аудит не заносятся и не рендерятся).
     */
    fun findTop10ByOrderByUpdatedAtDesc(): List<AppSetting>
}
