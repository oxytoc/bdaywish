-- V2: workspaces — команды (PLAN.md §4.2)
-- Реквизиты — чувствительные ПДн: payment_account только телефон СБП / маска карты (без PAN),
-- шифрование at-rest — на уровне приложения (§7). Вебхук-поле в MVP убрано.

CREATE TYPE payment_method_type AS ENUM ('PHONE_SBP', 'CARD');

CREATE TABLE workspaces (
    id                            BIGSERIAL PRIMARY KEY,
    name                          VARCHAR NOT NULL,
    invite_code                   VARCHAR NOT NULL UNIQUE,
    default_amount                INTEGER          NOT NULL DEFAULT 500,
    ask_wish_days_before          INTEGER          NOT NULL DEFAULT 21,
    start_fundraising_days_before INTEGER          NOT NULL DEFAULT 7,
    -- per-workspace TZ для расчёта «за N дней» и запуска крона (§13.5)
    timezone                      VARCHAR          NOT NULL DEFAULT 'Europe/Moscow',
    -- циклический FK: workspaces.default_treasurer_member_id → workspace_members(id).
    -- Колонка bigint NULL без FK; сам FK добавляется ALTER TABLE в конце V3 (PLAN.md §4).
    default_treasurer_member_id   BIGINT,
    payment_method_type           payment_method_type NOT NULL,
    payment_account               VARCHAR,
    payment_bank_name             VARCHAR,
    created_at                    TIMESTAMPTZ DEFAULT now()
);
