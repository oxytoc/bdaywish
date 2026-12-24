-- V1: users — учётные записи (PLAN.md §4.1)
-- Пароль — BCrypt (решение §13); consent_given_at — согласие на обработку ПДн (152-ФЗ).
CREATE TABLE users (
    id                       BIGSERIAL PRIMARY KEY,
    email                    VARCHAR     NOT NULL UNIQUE,
    password_hash            VARCHAR     NOT NULL,
    full_name                VARCHAR,
    email_verified           BOOLEAN     NOT NULL DEFAULT FALSE,
    consent_given_at         TIMESTAMPTZ,
    -- активный workspace (дублирует сессию); FK нет — workspaces создаётся в V2 (цикл)
    last_active_workspace_id BIGINT,
    created_at               TIMESTAMPTZ DEFAULT now()
);
