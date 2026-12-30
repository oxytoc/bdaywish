#!/usr/bin/env bash
# ============================================================
# BdayWish — бэкапы PostgreSQL:
# шифрованные дампы, авто-удаление старых копий через 14–30 дней,
# тест восстановления.
#
# Использование: scripts/backup.sh <backup|restore <file>|restore-test [file]>
#
#   backup             pg_dump -Fc → шифрование (openssl aes-256-cbc, pbkdf2) →
#                      $BACKUP_DIR/birthday-<timestamp>.dump.enc + retention
#                      (авто-удаление копий старше BACKUP_RETENTION_DAYS дней).
#
#   restore <file>     Дешифровка дампа и восстановление в целевую БД
#                      ($POSTGRES_DB; при отсутствии — создаётся). Аварийное
#                      восстановление: перетирает содержимое целевой БД.
#
#   restore-test [file]
#                      Проверка бэкапа БЕЗ касания боевых данных: дешифровка →
#                      восстановление во ВРЕМЕННУЮ scratch-БД
#                      ($BACKUP_SCRATCH_DB) → проверка читаемости (таблицы
#                      восстановлены) → удаление scratch-БД.
#                      Файл по умолчанию — самый свежий в $BACKUP_DIR.
#
# Доступ к PostgreSQL — два режима (BACKUP_MODE):
#   docker (default)   дамп снимается через `docker exec` в контейнер PostgreSQL
#                      (контейнер: BACKUP_PG_CONTAINER либо сервис postgres
#                      основного docker-compose.yml). Внутри контейнера —
#                      локальный сокет, пароль не нужен. Так работают
#                      `make backup` / `make backup-restore-test` на хосте.
#   direct             pg_dump/pg_restore/psql НАПРЯМУЮ по сети (PGHOST/PGPORT/
#                      PGPASSWORD; дефолты postgres:5432 + POSTGRES_PASSWORD).
#                      Без Docker CLI внутри — так работает sidecar-контейнер
#                      авто-бэкапов docker/Dockerfile.backup (сервис backup
#                      в docker-compose.yml: cron + BACKUP_CRON).
#
# Переменные окружения (также загружаются из .env):
#   BACKUP_MODE            docker|direct (default docker) — см. выше
#   BACKUP_ENCRYPTION_KEY   ОБЯЗАТЕЛЬНА — ключ шифрования дампов:
#                           openssl rand -base64 32
#   BACKUP_DIR              каталог бэкапов (default ./backups — в .gitignore)
#   BACKUP_RETENTION_DAYS   срок хранения копий (default 30; 14–30)
#   BACKUP_PG_CONTAINER     контейнер PostgreSQL (default определяется через compose;
#                           только для BACKUP_MODE=docker)
#   BACKUP_SCRATCH_DB       scratch-БД для restore-test (default birthday_restore_test)
#   POSTGRES_DB/USER        целевая БД и пользователь (default birthday/postgres)
#   PGHOST/PGPORT/PGPASSWORD координаты БД для BACKUP_MODE=direct
#
# Makefile: make backup / make backup-restore-test.
# Регулярность в Docker-стеке: сервис backup (BACKUP_ENABLED/BACKUP_CRON/
# BACKUP_ON_STARTUP в .env). Для jar-на-хосте — свой cron, например:
#   0 3 * * * cd /opt/bdaywish && BACKUP_ENCRYPTION_KEY='...' scripts/backup.sh backup >> backups/backup.log 2>&1
# ============================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
cd "$PROJECT_DIR"

MODE="${1:-}"
FILE_ARG="${2:-}"

log() { printf '[backup.sh] %s\n' "$*"; }
die() { echo "Ошибка: $*" >&2; exit 1; }

usage() {
  cat >&2 <<'EOF'
Использование: scripts/backup.sh <backup|restore <file>|restore-test [file]>

  backup               зашифрованный дамп PostgreSQL + retention (удаление старых копий)
  restore <file>       дешифровка и восстановление в целевую БД (POSTGRES_DB)
  restore-test [file]  восстановление в временную scratch-БД + проверка читаемости
                       (боевые данные НЕ затрагиваются; файл по умолчанию — последний бэкап)

Обязательно: BACKUP_ENCRYPTION_KEY (генерация: openssl rand -base64 32).
Режим доступа к БД: BACKUP_MODE=docker (default; нужен Docker CLI) или
BACKUP_MODE=direct (pg_dump/psql по сети: PGHOST/PGPORT/PGPASSWORD; используется
sidecar-контейнером авто-бэкапов docker/Dockerfile.backup).
Переопределение контейнера БД (docker-режим): BACKUP_PG_CONTAINER=<контейнер>.
EOF
}

case "$MODE" in
  -h|--help)
    usage
    exit 0
    ;;
  backup|restore|restore-test)
    ;;
  "")
    usage
    exit 1
    ;;
  *)
    echo "Ошибка: неизвестный режим '${MODE}'" >&2
    usage
    exit 1
    ;;
esac

# .env — та же база, что и у scripts/run.sh, но С ПРИОРИТЕТОМ окружения: явно
# переданные переменные (smoke-тест, cron с env, BACKUP_PG_CONTAINER/POSTGRES_DB)
# важнее значений из .env — иначе не переопределить их без правки .env.
# Формат: KEY=VALUE (комментарии/пустые строки игнорируются; кавычки снимаются).
load_env_file() {
  [[ -f .env ]] || return 0
  local line key val
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line#"${line%%[![:space:]]*}"}"                 # трим leading whitespace
    if [[ -z "$line" || "$line" == \#* ]]; then continue; fi
    if [[ "$line" == export\ * ]]; then line="${line#export }"; fi
    if [[ "$line" != *=* ]]; then continue; fi
    key="${line%%=*}"
    val="${line#*=}"
    key="${key%"${key##*[![:space:]]}"}"                    # трим key
    val="${val#"${val%%[![:space:]]*}"}"                    # трим val
    if [[ "$val" == \"*\" || "$val" == \'*\' ]]; then       # снять парные кавычки
      val="${val:1:${#val}-2}"
    fi
    if [[ "$key" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then
      # Ставим только если переменной ЕЩЁ НЕТ в окружении (явный env приоритетнее)
      if [[ -z "${!key+set}" ]]; then
        printf -v "$key" '%s' "$val"
        export "$key"
      fi
    fi
  done < .env
}
load_env_file

BACKUP_DIR="${BACKUP_DIR:-$PROJECT_DIR/backups}"
BACKUP_RETENTION_DAYS="${BACKUP_RETENTION_DAYS:-30}"
BACKUP_SCRATCH_DB="${BACKUP_SCRATCH_DB:-birthday_restore_test}"
BACKUP_MODE="${BACKUP_MODE:-docker}"
POSTGRES_DB="${POSTGRES_DB:-birthday}"
POSTGRES_USER="${POSTGRES_USER:-postgres}"

# Guard restore-test: scratch-БД НЕ должна совпадать с боевой — иначе
# DROP DATABASE снёс бы боевые данные вопреки декларации «боевые данные НЕ
# затрагиваются» (типичная причина — опечатка в .env). Проверка — СРАЗУ после
# резолва переменных, до любых обращений к БД (и до прочих проверок окружения).
[[ "$BACKUP_SCRATCH_DB" != "$POSTGRES_DB" ]] || die "BACKUP_SCRATCH_DB (${BACKUP_SCRATCH_DB}) совпадает с боевой БД (${POSTGRES_DB}) — restore-test отказан"

case "$BACKUP_MODE" in
  docker|direct) ;;
  *) die "BACKUP_MODE — docker|direct (получено: '${BACKUP_MODE}')" ;;
esac

if [[ -z "${BACKUP_ENCRYPTION_KEY:-}" ]]; then
  die "BACKUP_ENCRYPTION_KEY не задана — без неё дампы не шифруются. Генерация: openssl rand -base64 32; добавьте в .env"
fi
command -v openssl >/dev/null 2>&1 || die "openssl не найден в PATH"
[[ "$BACKUP_RETENTION_DAYS" =~ ^[0-9]+$ ]] || die "BACKUP_RETENTION_DAYS — целое число дней (получено: '${BACKUP_RETENTION_DAYS}')"
if (( BACKUP_RETENTION_DAYS < 14 || BACKUP_RETENTION_DAYS > 30 )); then
  log "ВНИМАНИЕ: BACKUP_RETENTION_DAYS=${BACKUP_RETENTION_DAYS} вне диапазона 14–30 дней"
fi

# ---------- Доступ к PostgreSQL ----------

# direct-режим: клиенты PostgreSQL должны быть в PATH (sidecar-образ их ставит);
# координаты БД — из PG* (дефолты postgres:5432), пароль — PGPASSWORD/POSTGRES_PASSWORD.
PG_CONTAINER=""
if [[ "$BACKUP_MODE" == "direct" ]]; then
  for bin in pg_dump pg_restore psql; do
    command -v "$bin" >/dev/null 2>&1 || die "BACKUP_MODE=direct, но ${bin} не найден в PATH"
  done
  export PGHOST="${PGHOST:-postgres}"
  export PGPORT="${PGPORT:-5432}"
  export PGPASSWORD="${PGPASSWORD:-${POSTGRES_PASSWORD:-postgres}}"
  log "PostgreSQL (direct): ${PGHOST}:${PGPORT}, БД '${POSTGRES_DB}'"
else
  command -v docker  >/dev/null 2>&1 || die "docker не найден — дамп снимается через docker exec в контейнер PostgreSQL"
  docker info        >/dev/null 2>&1 || die "docker демон не запущен"

  # Контейнер: BACKUP_PG_CONTAINER либо определяется через docker compose (сервис postgres).
  PG_CONTAINER="${BACKUP_PG_CONTAINER:-}"
  if [[ -z "$PG_CONTAINER" ]]; then
    PG_CONTAINER="$(docker compose ps -q postgres 2>/dev/null | head -n1 || true)"
  fi
  [[ -n "$PG_CONTAINER" ]] || die "Контейнер PostgreSQL не найден — поднимите стек (make run-prod) или задайте BACKUP_PG_CONTAINER=<контейнер>"
  log "Контейнер PostgreSQL: ${PG_CONTAINER}"
fi

# docker exec -i: stdin пробрасывается (нужен для восстановления дампа в pg_restore/psql);
# TTY не нужен (скрипт без терминала). В direct-режиме — прямой вызов бинарника.
if [[ "$BACKUP_MODE" == "direct" ]]; then
  pg() { "$@"; }
else
  pg() { docker exec -i "$PG_CONTAINER" "$@"; }
fi
# psql к служебной БД postgres (создание/удаление БД, проверки)
pg_admin() { pg psql -U "$POSTGRES_USER" -d postgres -v ON_ERROR_STOP=1 "$@"; }
# Best-effort удаление scratch-БД (используется trap'ом restore-test; IF EXISTS —
# идемпотентно, ошибки глотаем: cleanup не должен ронять скрипт)
drop_scratch_db() { pg_admin -c "DROP DATABASE IF EXISTS \"${BACKUP_SCRATCH_DB}\"" >/dev/null 2>&1 || true; }

# ---------- Шифрование ----------
# Явные -md sha256 и -iter 20000: дефолты различаются у реализаций openssl
# (LibreSSL/OpenSSL 1.x/3.x) — явные значения гарантируют, что бэкап, снятый на
# одной машине, дешифруется на любой другой. -pbkdf2 проверен эмпирически на
# macOS (LibreSSL 3.3.6): поддерживается наравне с OpenSSL.
enc_flags=(-aes-256-cbc -pbkdf2 -salt -md sha256 -iter 20000 -pass env:BACKUP_ENCRYPTION_KEY)

# ---------- backup ----------

do_backup() {
  mkdir -p "$BACKUP_DIR"
  local stamp file tmp
  stamp="$(date +%Y%m%d-%H%M%S)"
  file="$BACKUP_DIR/birthday-${stamp}.dump.enc"
  tmp="${file}.part"

  # Осиротевшие .part: trap EXIT удаляет временный файл при ЛЮБОМ выходе из
  # функции (ошибка пайплайна, SIGINT/SIGTERM, прерванный set -e) — раньше
  # .part удалялся только в ветке if ! pipeline. SIGKILL не ловится ничем —
  # страховка: retention ниже дополнительно матчит *.dump.enc.part (обрубок
  # от убитого процесса доживёт retention-срок и удалится автоматически).
  # После успешного mv временного файла уже нет — trap снимаем (иначе на
  # выходе скрипта $tmp будет unbound под set -u).
  trap 'rm -f "$tmp"' EXIT

  log "Снимаю дамп БД '${POSTGRES_DB}' (pg_dump -Fc) и шифрую..."
  # Пишем в .part и переносим только при успехе: при падении пайплайна
  # (pipefail) .dump.enc не появляется, .part убирает trap EXIT.
  if ! pg pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc \
       | openssl enc "${enc_flags[@]}" -out "$tmp"; then
    die "Не удалось снять бэкап (ошибка дампа или шифрования)"
  fi
  mv "$tmp" "$file"
  trap - EXIT
  log "✓ Бэкап: ${file} ($(du -h "$file" | cut -f1 | tr -d ' '))"

  # Retention: удаляем копии старше BACKUP_RETENTION_DAYS (14–30 дней).
  # Матчим и *.dump.enc.part — страховка от SIGKILL-обрубков (см. trap выше).
  local deleted
  deleted="$(find "$BACKUP_DIR" -maxdepth 1 \
    \( -name 'birthday-*.dump.enc' -o -name 'birthday-*.dump.enc.part' \) \
    -mtime "+${BACKUP_RETENTION_DAYS}" -print -delete | wc -l | tr -d ' ')"
  if [[ "$deleted" -gt 0 ]]; then
    log "Retention: удалено старых копий: ${deleted} (старше ${BACKUP_RETENTION_DAYS} дн.)"
  fi
}

# ---------- restore ----------

# Дешифровка дампа → stdout
decrypt() {
  [[ -f "$1" ]] || die "Файл бэкапа не найден: $1"
  openssl enc -d "${enc_flags[@]}" -in "$1"
}

# Восстановление зашифрованного дампа в БД $1 (--clean --if-exists — идемпотентный
# повторный restore; --no-owner — владелец определяется целевой БД)
restore_to_db() {
  local db="$1" src="$2"
  decrypt "$src" | pg pg_restore -U "$POSTGRES_USER" -d "$db" --no-owner --clean --if-exists
}

do_restore() {
  local db="${POSTGRES_DB}"
  # Целевая БД должна существовать — создаём, если нет
  if ! pg_admin -tAc "SELECT 1 FROM pg_database WHERE datname = '${db}'" | grep -q 1; then
    log "Целевая БД '${db}' не существует — создаю"
    pg_admin -c "CREATE DATABASE \"${db}\""
  fi
  log "Восстанавливаю '${FILE_ARG}' в БД '${db}'..."
  restore_to_db "$db" "$FILE_ARG"
  log "✓ Восстановление в '${db}' завершено"
}

do_restore_test() {
  local file="${FILE_ARG:-}"
  if [[ -z "$file" ]]; then
    file="$(ls -1t "$BACKUP_DIR"/birthday-*.dump.enc 2>/dev/null | head -n1 || true)"
    [[ -n "$file" ]] || die "В ${BACKUP_DIR} нет бэкапов — сначала: scripts/backup.sh backup"
  fi

  log "restore-test: файл '${file}'; scratch-БД '${BACKUP_SCRATCH_DB}' (боевые данные не затрагиваются)"

  # Scratch-БД осиротевала, если скрипт умирает по set -e между CREATE и DROP
  # (например, контейнер умер на psql-проверке читаемости) — trap EXIT делает
  # best-effort удаление при любом выходе из функции. На happy path БД удаляется
  # явно ниже; trap идемпотентен (IF EXISTS) и срабатывает при последующем
  # выходе скрипта безвредно.
  trap drop_scratch_db EXIT

  # scratch-БД: сносим остаток после прошлого запуска → создаём → восстанов → провер → сносим
  pg_admin -c "DROP DATABASE IF EXISTS \"${BACKUP_SCRATCH_DB}\""
  pg_admin -c "CREATE DATABASE \"${BACKUP_SCRATCH_DB}\""

  if ! restore_to_db "$BACKUP_SCRATCH_DB" "$file"; then
    die "restore-test: не удалось восстановить дамп в scratch-БД"
  fi

  # Проверка читаемости: в public-схеме должны быть восстановлены таблицы
  local tables
  tables="$(pg psql -U "$POSTGRES_USER" -d "$BACKUP_SCRATCH_DB" -tAc \
    "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public'" | tr -d '[:space:]')"
  if [[ "${tables:-0}" -lt 1 ]]; then
    die "restore-test: scratch-БД пуста — таблицы в public-схеме не восстановлены"
  fi

  drop_scratch_db
  log "✓ restore-test OK: восстановлено и читаемо таблиц: ${tables}; scratch-БД удалена"
}

# ---------- Main ----------

case "$MODE" in
  backup)
    do_backup
    ;;
  restore)
    [[ -n "$FILE_ARG" ]] || die "restore требует файл: scripts/backup.sh restore <file>"
    do_restore
    ;;
  restore-test)
    do_restore_test
    ;;
esac
