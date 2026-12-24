-- V6: contributions — взносы (PLAN.md §4.5)
-- Audit без отдельной таблицы (§13.11): status/sent_at/confirmed_at/confirmed_by_member_id.
-- Flow без регистрации (§13.10): персональный payment_token → /pay/{payment_token},
-- токен одноразовый (после SENT/CONFIRMED статус не меняется) + rate-limit.

CREATE TYPE contribution_status AS ENUM ('PENDING', 'SENT', 'CONFIRMED');

CREATE TABLE contributions (
    id                     BIGSERIAL PRIMARY KEY,
    event_id               BIGINT   NOT NULL,
    payer_member_id        BIGINT   NOT NULL,
    amount                 INTEGER  NOT NULL,
    payment_token          VARCHAR  NOT NULL UNIQUE,
    status                 contribution_status NOT NULL DEFAULT 'PENDING',
    -- время клика «Я перевёл»
    sent_at                TIMESTAMPTZ,
    -- время проверки ответственным
    confirmed_at           TIMESTAMPTZ,
    confirmed_by_member_id BIGINT,
    updated_at             TIMESTAMPTZ,

    CONSTRAINT uq_contributions_event_payer
        UNIQUE (event_id, payer_member_id),

    -- каскады (§4.7, сводка): ... → birthday_events → contributions
    CONSTRAINT fk_contributions_event
        FOREIGN KEY (event_id) REFERENCES birthday_events (id) ON DELETE CASCADE,
    CONSTRAINT fk_contributions_payer_member
        FOREIGN KEY (payer_member_id) REFERENCES workspace_members (id) ON DELETE CASCADE,
    -- Взнос и audit-запись переживают удаление колеги: confirmed_by_member_id обнуляется (§13.11)
    CONSTRAINT fk_contributions_confirmed_by_member
        FOREIGN KEY (confirmed_by_member_id) REFERENCES workspace_members (id) ON DELETE SET NULL
);

CREATE INDEX idx_contributions_event_id ON contributions (event_id);
