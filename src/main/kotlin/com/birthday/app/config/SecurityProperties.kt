package com.birthday.app.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Свойства безопасности (`app.security.*`).
 *
 * - [encryptionKey] — base64-ключ AES-256 (32 байта) для шифрования реквизитов at-rest
 * (`app.security.encryption-key` / env `APP_ENCRYPTION_KEY`): `workspaces.payment_account` /
 * `payment_bank_name` и `birthday_events.custom_payment_details`.
 * Генерация: `openssl rand -base64 32`.
 *
 * Поведение без ключа:
 * - профиль `prod` — **fail-fast на старте** (IllegalStateException): реквизиты — чувствительные
 * ПДн, тихий plaintext-режим в проде недопустим;
 * - dev (`!prod`) — ключ отсутствует → шифрование ВЫКЛЮЧЕНО (plaintext passthrough + log.warn);
 * - невалидный ключ (не base64 / не 32 байта) — fail-fast в ЛЮБОМ профиле (ошибка конфигурации).
 *
 * Дефолт дублируется в application.yml.
 */
@Component
@ConfigurationProperties(prefix = "app.security")
class SecurityProperties {

    /** Base64-ключ AES-256 (32 байта); пусто → см. KDoc класса (prod — fail-fast, dev — passthrough). */
    var encryptionKey: String = ""
}
