-- V10: magic_token_consumed_at — одноразовость вишлист-токена (PLAN.md §5 M7.3, §13.15).
-- Токен гасится ПОСЛЕ первого успешного сохранения вишлиста (EventService.saveWish):
-- колонка-метка времени гашения, а НЕ обнуление magic_token (NOT NULL UNIQUE сохраняется
-- для аудита — как invite_token до claim-flow… здесь токен остаётся в строке навсегда).
-- Колонка nullable: NULL — токен активен; NOT NULL — вишлист сохранён, форма закрыта,
-- ссылка перевыпускается (новый magic_token + TTL, consumed_at → NULL).
-- Время в БД — UTC (конвенция проекта).
--
-- Backfill существующих строк: события в статусе WISH_RECEIVED уже получили вишлист —
-- их токен считается погашенным (иначе после деплоя старый токен оставался бы живым
-- для редактирования — дефект UI 15 / §0.2 п.4). Остальные статусы не трогаем:
-- у UPCOMING/FUNDRAISING/COMPLETED токен и так закрыт статус-гейтом формы.

ALTER TABLE birthday_events
    ADD COLUMN magic_token_consumed_at TIMESTAMPTZ;

UPDATE birthday_events
SET magic_token_consumed_at = now()
WHERE status = 'WISH_RECEIVED';
