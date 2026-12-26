package com.birthday.app.common

import com.birthday.app.config.FieldEncryption
import jakarta.persistence.AttributeConverter

/**
 * JPA-конвертер шифрования строковых колонок at-rest (PLAN.md §5 M6, §4.2/§7, MINOR-5 ревью M5):
 * `workspaces.payment_account` / `workspaces.payment_bank_name` — реквизиты treasurer'а,
 * чувствительные ПДн (PAN не храним — только маска/телефон).
 *
 * AES-256-GCM через [FieldEncryption] (статический холдер — конвертер создаёт Hibernate, не Spring).
 * **Dual-read:** при чтении legacy plaintext (нет префикса `ENC:v1:`) возвращается как есть.
 * [convertToDatabaseColumn] шифрует ВСЕГДА, поэтому строка мигрирует на шифртекст при первом
 * РЕАЛЬНОМ UPDATE. Нюанс (ревью M6a): на managed dirty-check пути при неизменном атрибуте UPDATE
 * не происходит — legacy plaintext останется в БД до первого реального изменения поля
 * (функционально безопасно: dual-read покрывает чтение).
 *
 * Шифрование выключено (dev без ключа — [FieldEncryption.active] == null) → passthrough
 * (plaintext в обе стороны); в prod ключ обязателен (fail-fast на старте, см. [SecurityProperties]).
 * НИКОГДА не логируем значения (ни plaintext, ни шифртекст).
 */
class EncryptedStringConverter : AttributeConverter<String, String> {

    override fun convertToDatabaseColumn(attribute: String?): String? {
        if (attribute == null) return null
        val encryption = FieldEncryption.active ?: return attribute // шифрование выключено (dev) — passthrough
        return encryption.encrypt(attribute)
    }

    override fun convertToEntityAttribute(dbData: String?): String? {
        if (dbData == null) return null
        val encryption = FieldEncryption.active ?: return dbData // шифрование выключено — legacy passthrough
        return encryption.decrypt(dbData) // dual-read: legacy plaintext → как есть
    }
}
