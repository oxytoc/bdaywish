-- V11: частичный индекс под запрос входящих приглашений на дашборде (M10.4).
-- Выборка: строки workspace_members с нормализованным email пользователя, ещё не
-- привязанные к аккаунту (user_id IS NULL) и с живым invite_token IS NOT NULL.
-- Привязанные к аккаунту строки (после claim) и строки без токена (погашенный/перевыпущенный
-- инвайт) в индекс не попадают — он остаётся компактным. Время в БД — UTC (правило проекта).

CREATE INDEX idx_workspace_members_invite_email
    ON workspace_members (email)
    WHERE user_id IS NULL AND invite_token IS NOT NULL;
