-- V7: notification_logs — outbox + защита от дублей (PLAN.md §4.6)
-- Ключ идемпотентности: unique (event_id, member_id, type, remind_no) —
-- remind_no=0 первичное, 1..N напоминания; дубли невозможны, серия работает (AGENTS.md §5).
-- Outbox: PENDING пишется в той же транзакции, что и событие/взнос; sender читает
-- PENDING/ERROR с next_retry_at <= now() и отправляет с ретраями/backoff.
-- channel: только EMAIL/VK — вебхук отложен (MVP).

CREATE TYPE notification_channel AS ENUM ('EMAIL', 'VK');

CREATE TYPE notification_status AS ENUM ('PENDING', 'SENT', 'ERROR');

CREATE TABLE notification_logs (
    id            BIGSERIAL PRIMARY KEY,
    -- NOT NULL: ключ идемпотентности не должен «дырять» из-за NULL —
    -- UNIQUE с NULL-колонками не гарантирует уникальность (MINOR-1)
    event_id      BIGINT              NOT NULL,
    member_id     BIGINT              NOT NULL,
    channel       notification_channel NOT NULL,
    -- WISH_REQUEST / FUNDRAISING_START / PAYMENT_REMINDER
    type          VARCHAR             NOT NULL,
    remind_no     INTEGER             NOT NULL DEFAULT 0,
    status        notification_status NOT NULL DEFAULT 'PENDING',
    attempts      INTEGER             NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMPTZ,
    error_message TEXT,
    created_at    TIMESTAMPTZ DEFAULT now(),
    sent_at       TIMESTAMPTZ,

    CONSTRAINT uq_notification_logs_idempotency
        UNIQUE (event_id, member_id, type, remind_no),

    -- Логи привязаны к событию и колеге: удаление workspace сносит их каскадно
    -- (§13.12: удаление команды = каскад всех её данных; NO ACTION-FK блокировал бы удаление)
    CONSTRAINT fk_notification_logs_event
        FOREIGN KEY (event_id) REFERENCES birthday_events (id) ON DELETE CASCADE,
    CONSTRAINT fk_notification_logs_member
        FOREIGN KEY (member_id) REFERENCES workspace_members (id) ON DELETE CASCADE
);
