#!/usr/bin/env bash
# ============================================================
# BdayWish — entrypoint sidecar-контейнера авто-бэкапов
# (docker/Dockerfile.backup, сервис backup в docker-compose.yml).
#
# Кто запускает бэкапы: dcron внутри контейнера по BACKUP_CRON — хостовый cron
# не нужен. Флаги (переменные окружения, см. .env.example / docker-compose.yml):
#
#   BACKUP_ENABLED        true (default) — авто-бэкапы включены;
#                         любое другое значение — контейнер запускается, но
#                         простаивает (sleep infinity).
#   BACKUP_CRON           cron-выражение запуска (default "0 3 * * *" —
#                         ежедневно в 03:00 серверного времени).
#   BACKUP_ON_STARTUP     true — снять бэкап сразу при старте контейнера
#                         (например, после деплоя/восстановления); default false.
#   BACKUP_ENCRYPTION_KEY ОБЯЗАТЕЛЕН для шифрования дампов (иначе каждый прогон
#                         падает; entrypoint предупреждает об этом на старте).
#
# Остальные переменные (BACKUP_DIR, BACKUP_RETENTION_DAYS, POSTGRES_DB/USER,
# PGHOST/PGPORT/PGPASSWORD) передаёт docker-compose.yml — см. scripts/backup.sh.
# Режим BACKUP_MODE=direct задан в Dockerfile.backup (pg_dump по сети backend,
# без Docker CLI внутри контейнера).
# ============================================================
set -euo pipefail

BACKUP_ENABLED="${BACKUP_ENABLED:-true}"
BACKUP_CRON="${BACKUP_CRON:-0 3 * * *}"
BACKUP_ON_STARTUP="${BACKUP_ON_STARTUP:-false}"
LOG_FILE="${BACKUP_LOG_FILE:-/var/log/backup.log}"
BACKUP_SCRIPT="/opt/bdaywish/backup.sh"

if [[ "$BACKUP_ENABLED" != "true" ]]; then
  echo "[backup] BACKUP_ENABLED='${BACKUP_ENABLED}' — авто-бэкапы отключены, контейнер простаивает"
  exec sleep infinity
fi

# Preflight: без ключа шифрования КАЖДЫЙ прогон будет падать — предупреждаем
# сразу на старте (cron-строка всё равно отработает по расписанию и упадёт в лог).
if [[ -z "${BACKUP_ENCRYPTION_KEY:-}" ]]; then
  echo "[backup] ВНИМАНИЕ: BACKUP_ENCRYPTION_KEY пуста — бэкапы будут ПАДАТЬ." >&2
  echo "[backup] Генерация: openssl rand -base64 32; добавьте в .env и пересоздайте контейнер." >&2
fi

# crontab из BACKUP_CRON (dcron читает /etc/crontabs/root; вывод — в общий лог,
# который entrypoint ниже стримит в stdout контейнера → docker logs).
echo "${BACKUP_CRON} ${BACKUP_SCRIPT} backup >> ${LOG_FILE} 2>&1" > /etc/crontabs/root
echo "[backup] Авто-бэкапы включены: cron '${BACKUP_CRON}', лог ${LOG_FILE}, BACKUP_ON_STARTUP=${BACKUP_ON_STARTUP}"

run_backup() {
  echo "[backup] $(date '+%Y-%m-%d %H:%M:%S') — запуск бэкапа..."
  if "$BACKUP_SCRIPT" backup >>"$LOG_FILE" 2>&1; then
    echo "[backup] $(date '+%Y-%m-%d %H:%M:%S') — бэкап завершён успешно"
  else
    echo "[backup] $(date '+%Y-%m-%d %H:%M:%S') — ОШИБКА бэкапа (подробности в ${LOG_FILE})" >&2
  fi
}

if [[ "$BACKUP_ON_STARTUP" == "true" ]]; then
  run_backup
fi

touch "$LOG_FILE"

# dcron (dillon's cron): -f foreground, -L /dev/stdout — логи демона в stdout
# контейнера (docker logs); вывод самих джобов уже редиректится в $LOG_FILE
# crontab-строкой, а tail ниже стримит его же в stdout.
crond -f -l 7 -L /dev/stdout &
CRON_PID=$!
tail -n +1 -F "$LOG_FILE" &
TAIL_PID=$!

trap 'kill "$CRON_PID" "$TAIL_PID" 2>/dev/null || true' TERM INT
wait