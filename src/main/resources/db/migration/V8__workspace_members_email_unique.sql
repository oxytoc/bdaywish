-- V8: частичный уникальный индекс (workspace_id, email) WHERE email IS NOT NULL (PLAN.md §4.3).
-- Защита от TOCTOU-дублей email в пределах workspace (MINOR-4 ревью M2): application-проверка
-- existsByWorkspaceIdAndEmail в MemberService не закрывает гонку двух админов (между проверкой
-- и INSERT другой транзакция могла уже вставить тот же email) — финальный guard на уровне БД.
-- Частичный (WHERE email IS NOT NULL): email опционален (null до/без claim), а NULL в PostgreSQL
-- не равны друг другу — индекс покрывает только непустые email.

CREATE UNIQUE INDEX ux_workspace_members_ws_email
    ON workspace_members (workspace_id, email)
    WHERE email IS NOT NULL;