-- V9: invite_token_expires_at — TTL инвайт-токена (PLAN.md §5 M6, §13.13 — долг M2/MINOR-4 ревью M5).
-- §7: «TTL обязателен» для токенов. invite_token хранится ОТКРЫТО (решение M6, задокументировано
-- в PLAN.md): одноразовость гашением после claim (invite_token → null), resend заменяет токен,
-- публичный /invite/{token} под rate-limit — хэш не вводится, добавляется только TTL (~7 дней).
-- Backfill существующих строк: где invite_token NOT NULL (активный инвайт) — expiry now() + 7 дней.
-- Колонка nullable: у погашенных (claim'нутых) инвайтов invite_token = null — TTL им не нужен.

ALTER TABLE workspace_members
    ADD COLUMN invite_token_expires_at TIMESTAMPTZ;

UPDATE workspace_members
SET invite_token_expires_at = now() + INTERVAL '7 days'
WHERE invite_token IS NOT NULL;
