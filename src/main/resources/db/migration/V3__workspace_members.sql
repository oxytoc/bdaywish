-- V3: workspace_members — коллеги (PLAN.md §4.3)
-- Claim-flow + 152-ФЗ (§13.1): админ заводит member с минимальным набором и подтверждает
-- согласие коллеги; активация по /invite/{token} (invite_token → users.consent_given_at).

CREATE TYPE workspace_member_role AS ENUM ('ADMIN', 'MEMBER');

CREATE TABLE workspace_members (
    id                  BIGSERIAL PRIMARY KEY,
    workspace_id        BIGINT   NOT NULL,
    -- null до активации (claim-flow)
    user_id             BIGINT,
    display_name        VARCHAR  NOT NULL,
    role                workspace_member_role NOT NULL DEFAULT 'MEMBER',
    birth_date          DATE     NOT NULL,
    email               VARCHAR,
    -- токен для /invite/{token} (активация/claim); генерится при добавлении
    invite_token        VARCHAR  UNIQUE,
    invite_sent_at      TIMESTAMPTZ,
    vk_user_id          BIGINT,
    vk_messages_allowed BOOLEAN  NOT NULL DEFAULT FALSE,
    -- выбор каналов (EMAIL/VK); валидация по наличию контактов — на уровне приложения
    notify_channels     TEXT[]   DEFAULT '{}',
    created_at          TIMESTAMPTZ DEFAULT now(),

    CONSTRAINT fk_workspace_members_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    -- «Удалить аккаунт» не блокируется: участник переживает удаление аккаунта,
    -- user_id обнуляется (политикой чистки ПДн займётся M6, §13.12)
    CONSTRAINT fk_workspace_members_user
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE SET NULL
);

CREATE INDEX idx_workspace_members_workspace_id
    ON workspace_members (workspace_id);

-- частичный индекс: привязанные к аккаунту участники
CREATE INDEX idx_workspace_members_workspace_user
    ON workspace_members (workspace_id, user_id)
    WHERE user_id IS NOT NULL;

-- Разрыв циклического FK (PLAN.md §4): treasurer-коллега уже существует —
-- добавляем FK workspaces.default_treasurer_member_id → workspace_members(id).
-- Принадлежность treasurer тому же workspace проверяется на уровне приложения.
-- SET NULL: удаление treasurer-коллеги не блокируется — ссылка обнуляется.
ALTER TABLE workspaces
    ADD CONSTRAINT fk_workspaces_treasurer
    FOREIGN KEY (default_treasurer_member_id) REFERENCES workspace_members (id) ON DELETE SET NULL;
