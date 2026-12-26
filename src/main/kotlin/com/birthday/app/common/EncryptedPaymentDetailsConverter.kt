package com.birthday.app.common

import com.birthday.app.config.FieldEncryption
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.persistence.AttributeConverter

/**
 * JPA-конвертер шифрования `birthday_events.custom_payment_details` (jsonb) at-rest
 * (PLAN.md §5 M6, §4.4/§7, MINOR-5 ревью M5) — реквизиты КОНКРЕТНОГО сбора
 * (формат `{method, account, bank}`, см. [com.birthday.app.birthday.model.BirthdayEvent]).
 *
 * **Схема jsonb сохраняется** (миграция не нужна — V10 не потребовалась): шифртекст кладётся
 * в jsonb-конверт `{"__enc": "ENC:v1:<base64url>"}` — один зарезервированный ключ-конверт
 * (в формате `{method, account, bank}` такого ключа нет). Чтение:
 * - есть `__enc` (String) → расшифровать → распарсить JSON → Map;
 * - нет `__enc` → **legacy plaintext jsonb-карта** → вернуть как есть (dual-read).
 *   [convertToDatabaseColumn] шифрует ВСЕГДА → строка мигрирует на шифртекст при первом РЕАЛЬНОМ
 *   UPDATE; при неизменном атрибуте UPDATE не происходит (dirty-check) — plaintext останется до
 *   первого изменения (функционально безопасно, нюанс ревью M6a).
 *
 * Map ↔ jsonb биндит `@JdbcTypeCode(SqlTypes.JSON)` сущности (конверт — тоже Map, jsonb-объект);
 * [FieldEncryption] — AES-256-GCM (статический холдер). Шифрование выключено (dev без ключа) →
 * passthrough карты как есть. НИКОГДА не логируем значения.
 */
class EncryptedPaymentDetailsConverter : AttributeConverter<Map<String, Any>, Map<String, Any>> {

    override fun convertToDatabaseColumn(attribute: Map<String, Any>?): Map<String, Any>? {
        if (attribute == null) return null
        val encryption = FieldEncryption.active ?: return attribute // шифрование выключено (dev) — passthrough
        val json = MAPPER.writeValueAsString(attribute)
        return mapOf(ENVELOPE_KEY to encryption.encrypt(json))
    }

    override fun convertToEntityAttribute(dbData: Map<String, Any>?): Map<String, Any>? {
        if (dbData == null) return null
        val envelope = dbData[ENVELOPE_KEY]
        if (envelope !is String) return dbData // legacy plaintext jsonb-карта — как есть (dual-read)
        val encryption = FieldEncryption.active
            ?: throw IllegalStateException(
                "custom_payment_details зашифрован, но шифрование выключено (ключ не задан) — " +
                    "задайте app.security.encryption-key (APP_ENCRYPTION_KEY)"
            )
        val json = encryption.decrypt(envelope)
        return MAPPER.readValue(json, object : TypeReference<Map<String, Any>>() {})
    }

    companion object {
        /**
         * Ключ-конверт шифртекста внутри jsonb (зарезервирован; в формате реквизитов
         * `{method, account, bank}` не используется — коллизия исключена).
         */
        const val ENVELOPE_KEY = "__enc"

        private val MAPPER = ObjectMapper()
    }
}
