-- V4: auth_tokens — email-верификация и сброс пароля (PLAN.md §4.7)
-- В БД хранится только ХЭШ токена; открытый токен — только в письме.

CREATE TYPE auth_token_type AS ENUM ('EMAIL_VERIFY', 'PASSWORD_RESET');

CREATE TABLE auth_tokens (
    id          BIGSERIAL PRIMARY KEY,
    user_id     BIGINT NOT NULL,
    type        auth_token_type NOT NULL,
    token_hash  VARCHAR    NOT NULL,
    expires_at  TIMESTAMPTZ NOT NULL,
    used_at     TIMESTAMPTZ,
    created_at  TIMESTAMPTZ DEFAULT now(),

    -- users → auth_tokens: CASCADE (§4.7, сводка каскадов)
    CONSTRAINT fk_auth_tokens_user
        FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
);

CREATE INDEX idx_auth_tokens_user_type
    ON auth_tokens (user_id, type);
