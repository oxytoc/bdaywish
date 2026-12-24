-- V5: birthday_events — конкретный ДР в году (PLAN.md §4.4)
-- Статусная модель (§13.2): UPCOMING → WISH_REQUESTED → WISH_RECEIVED (опц.) → FUNDRAISING → COMPLETED.
-- custom_payment_details — реквизиты сбора (шифровать at-rest, §7).
-- magic_token_expires_at — обязательный TTL вишлист-токена (§7, AGENTS.md).

CREATE TYPE birthday_event_status AS ENUM
    ('UPCOMING', 'WISH_REQUESTED', 'WISH_RECEIVED', 'FUNDRAISING', 'COMPLETED');

CREATE TYPE wish_type AS ENUM ('GIFT', 'MONEY', 'NONE');

CREATE TABLE birthday_events (
    id                     BIGSERIAL PRIMARY KEY,
    workspace_id           BIGINT   NOT NULL,
    birthday_member_id     BIGINT   NOT NULL,
    -- может быть null; запрет запуска FUNDRAISING без treasurer'а — уровень приложения (§4.4)
    treasurer_member_id    BIGINT,
    custom_payment_details JSONB,
    event_date             DATE     NOT NULL,
    -- стат-машина §13.2: событие создаётся в UPCOMING
    status                 birthday_event_status NOT NULL DEFAULT 'UPCOMING',
    -- NONE = именинник не ответил → при старте сбора трактуется как MONEY (§13.2)
    wish_type              wish_type,
    wish_text              TEXT,
    magic_token            VARCHAR  NOT NULL UNIQUE,
    magic_token_expires_at TIMESTAMPTZ NOT NULL,
    created_at             TIMESTAMPTZ DEFAULT now(),
    updated_at             TIMESTAMPTZ,

    CONSTRAINT uq_birthday_events_member_date
        UNIQUE (birthday_member_id, event_date),

    -- каскады (§4.7, сводка): workspaces → workspace_members → birthday_events → contributions
    CONSTRAINT fk_birthday_events_workspace
        FOREIGN KEY (workspace_id) REFERENCES workspaces (id) ON DELETE CASCADE,
    CONSTRAINT fk_birthday_events_birthday_member
        FOREIGN KEY (birthday_member_id) REFERENCES workspace_members (id) ON DELETE CASCADE,
    -- Событие переживает удаление колеги: treasurer_member_id обнуляется
    -- (§4.4 допускает null treasurer'а; запрет FUNDRAISING без treasurer'а — уровень приложения)
    CONSTRAINT fk_birthday_events_treasurer_member
        FOREIGN KEY (treasurer_member_id) REFERENCES workspace_members (id) ON DELETE SET NULL
);

CREATE INDEX idx_birthday_events_workspace_id ON birthday_events (workspace_id);
CREATE INDEX idx_birthday_events_event_date   ON birthday_events (event_date);
CREATE INDEX idx_birthday_events_status       ON birthday_events (status);
