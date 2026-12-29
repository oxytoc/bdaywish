package com.birthday.app.admin.repository

import com.birthday.app.admin.model.AppSetting
import org.springframework.data.jpa.repository.JpaRepository

/**
 * Репозиторий настроек приложения (`app_settings`). Доступ к настройкам — через
 * [com.birthday.app.admin.service.IntegrationSettingsService] (резолв «DB → env»,
 * шифрование секретов, аудит updated_at/updated_by); напрямую репозиторий используется
 * сервисом и тестами.
 */
interface AppSettingRepository : JpaRepository<AppSetting, String> {
}
