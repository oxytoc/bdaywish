package com.birthday.app.admin.model

import com.birthday.app.common.EncryptedStringConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/**
 * Настройка приложения (таблица `app_settings`, миграция V12): настройки интеграций
 * (email/VK) и планировщика. Ключи — строковые ([key], PRIMARY KEY), значения хранятся
 * зашифрованными ([valueEncrypted] — AES-256-GCM через [EncryptedStringConverter]; при
 * выключенном шифровании в dev — open-text passthrough, dual-read на чтении).
 *
 * [updatedAt]/[updatedBy] — минимум аудита изменений: кто и когда менял настройку
 * (значения секретов в аудит не заносятся — в колонках только шифртекст).
 */
@Entity
@Table(name = "app_settings")
class AppSetting {

    /** Ключ настройки (например `email.provider`, `vk.token`) — PRIMARY KEY. */
    @Id
    @Column(name = "key", nullable = false)
    var key: String = ""

    /** Значение (шифрование at-rest — [EncryptedStringConverter]); null — значение не задано. */
    @Convert(converter = EncryptedStringConverter::class)
    @Column(name = "value_encrypted")
    var valueEncrypted: String? = null

    /** Время последнего изменения (ставится сервисом при каждом upsert). */
    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant = Instant.now()

    /** Email пользователя, изменившего настройку (null — изменение вне UI, напр. вручную в БД). */
    @Column(name = "updated_by")
    var updatedBy: String? = null
}
