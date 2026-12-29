-- V12: роль супер-администратора проекта + настройки интеграций (админ-панель).
--
-- users.is_superadmin — отделён от ролей команды (workspace_members.role — ADMIN/MEMBER
-- внутри конкретной команды): это роль уровня всего сервиса, выдаётся один раз через env
-- APP_SUPERADMIN_EMAIL при старте или вручную в БД.
--
-- app_settings — настройки интеграций и планировщика (ключ → значение). Значения хранятся
-- зашифрованными (AES-GCM, ключ app.security.encryption-key / APP_ENCRYPTION_KEY; при
-- выключенном шифровании в dev — открытым текстом, dual-read на чтении). updated_at/updated_by —
-- минимум аудита изменений настроек (кто и когда менял; значения секретов в аудит не пишутся).

ALTER TABLE users
    ADD COLUMN is_superadmin BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE app_settings (
    key             VARCHAR     PRIMARY KEY,
    value_encrypted TEXT,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_by      VARCHAR
);
