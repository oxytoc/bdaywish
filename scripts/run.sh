#!/usr/bin/env bash
# ============================================================
# BdayWish — ЕДИНАЯ ТОЧКА ЗАПУСКА приложения на машине.
#
# Использование: scripts/run.sh <dev|prod> [--host]
#
#   dev — локальная разработка (приложение jar'ом на хосте):
#         * контейнер PostgreSQL поднимается автоматически
#           (docker/docker-compose.dev-db.yml; основной compose БД наружу не
#           пробрасывает, поэтому для хостового запуска — отдельный файл);
#         * stub-почта, insecure-куки (прямой HTTP :8080, без Caddy);
#         * БЕЗ хот-релоада — для live-разработки: make dev-db-up && ./gradlew bootRun.
#
#   prod — продакшен (по умолчанию): ПОЛНЫЙ СТЕК В DOCKER
#         (Caddy HTTPS + app + PostgreSQL, docker-compose.yml; какой Caddyfile —
#         из CADDYFILE в .env):
#         * одна команда скачивает/собирает/поднимает всё (up -d --build --wait)
#           и возвращает управление, стек работает в фоне;
#         * APP_IMAGE=ghcr.io/<owner>/<repo>:<tag> — деплой из ГОТОВОГО образа
#           GHCR (CI-релизы): pull вместо пересборки из исходников;
#         * нужны только Docker и .env (DOMAIN, ACME_EMAIL, POSTGRES_*, MAIL_*, VK_*);
#         * JDK на хосте НЕ нужен — сборка идёт внутри контейнера (temurin:21).
#
#   prod --host — продакшен jar'ом на хосте (без Docker-стека):
#         * конфиг из .env, secure-куки, SMTP-почта если задан MAIL_HOST;
#         * БД внешняя (скрипт её не поднимает); JDK 21 ставится автоматически.
#
# JDK 21 (Adoptium Temurin, LTS) устанавливается автоматически в .tools/jdk21,
# если её нет (см. scripts/jdk.sh) — нужен для dev и prod --host.
# Отдельная подготовка системы: scripts/setup.sh (make setup).
#
# Переменные окружения:
#   JAVA_OPTS                   — аргументы JVM, напр. JAVA_OPTS="-Xmx512m"
#   SERVER_PORT                 — порт приложения (default 8080)
#   POSTGRES_HOST_PORT          — порт dev-БД на хосте (default 5432; если занят —
#                                 автоматически выбирается свободный; заданное явно
#                                 значение соблюдается строго, при занятости — ошибка)
#   DATABASE_URL/USER/PASSWORD  — явные координаты БД (перекрывают всё)
#   APP_IMAGE                   — готовый образ app из GHCR (prod: pull вместо
#                                 пересборки; см. README «CI/CD и релизы»)
#
# CI/CD: make ci-setup / ci-build / ci-test / ci-run (RUN_MODE=dev|prod|'prod --host').
# ============================================================
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_ROOT"

usage() {
  cat >&2 <<'EOF'
Использование: scripts/run.sh <dev|prod> [--host]

  dev          локальная разработка: приложение jar'ом на хосте + контейнер
               PostgreSQL (docker/docker-compose.dev-db.yml поднимается сам).
               stub-почта, insecure-куки, HTTP :8080.
               Хот-релоада нет — для live-разработки: make dev-db-up && ./gradlew bootRun

  prod         продакшен: полный стек в Docker (Caddy HTTPS + app + PostgreSQL).
               Всё скачается/соберётся/поднимется одной командой (--wait), затем
               скрипт вернёт управление. Нужны только Docker и .env.
               APP_IMAGE=ghcr.io/<owner>/<repo>:<tag> — pull ГОТОВОГО образа из
               GHCR вместо пересборки (деплой CI-релиза; приватный GHCR — PAT
               с read:packages, docker login ghcr.io).

  prod --host  продакшен jar'ом на хосте (без Docker-стека): конфиг из .env,
               secure-куки, SMTP если задан MAIL_HOST; БД внешняя.

JDK 21 (Temurin LTS) при отсутствии ставится автоматически в .tools/jdk21
(scripts/jdk.sh). Подготовка системы целиком: scripts/setup.sh (make setup).

Примеры:
  scripts/run.sh dev
  scripts/run.sh prod                      # облачный сервер: всё одной командой
  JAVA_OPTS="-Xmx512m" scripts/run.sh prod --host
  SERVER_PORT=9090 scripts/run.sh dev

Переменные: JAVA_OPTS, SERVER_PORT, POSTGRES_HOST_PORT, DATABASE_URL/USER/PASSWORD,
APP_IMAGE (prod: готовый образ GHCR вместо пересборки).
CI/CD: make ci-setup / ci-build / ci-test / ci-run (RUN_MODE=dev|prod|'prod --host').
EOF
}

MODE="${1:-}"
VARIANT="${2:-}"

if [[ "$MODE" == "-h" || "$MODE" == "--help" ]]; then
  usage
  exit 0
fi
if [[ -z "$MODE" ]]; then
  usage
  exit 1
fi
case "$MODE" in
  dev)
    if [[ -n "$VARIANT" ]]; then
      echo "Ошибка: режим dev не принимает '${VARIANT}' (допустим только prod --host)" >&2
      exit 1
    fi
    ;;
  prod)
    case "$VARIANT" in
      ""|--host) ;;
      *)
        echo "Ошибка: неизвестный вариант prod '${VARIANT}' (ожидается --host)" >&2
        usage
        exit 1
        ;;
    esac
    ;;
  *)
    echo "Ошибка: неизвестный режим '${MODE}'" >&2
    usage
    exit 1
    ;;
esac

log() { printf '[run.sh:%s] %s\n' "$MODE" "$*"; }

# ---------- JDK 21 (авто-установка, если нет) ----------

ensure_jdk() {
  local home
  if ! home="$(bash scripts/jdk.sh ensure)"; then
    echo "Ошибка: не удалось обеспечить JDK 21 (см. вывод выше)." >&2
    exit 1
  fi
  if [[ -n "$home" ]]; then
    export JAVA_HOME="$home"
    export PATH="$home/bin:$PATH"
    log "JDK 21: JAVA_HOME=${JAVA_HOME}"
  else
    log "JDK: использую системную java (≥21)"
  fi
}

# ---------- Конфигурация ----------

# .env (если есть) — общая база для режимов на хосте; экспортируем, чтобы
# и приложение, и docker compose (интерполяция переменных) видели одно и то же.
load_env_file() {
  if [[ -f .env ]]; then
    log "Загружаю .env"
    set -a
    # shellcheck disable=SC1091
    source .env
    set +a
  fi
}

# Fail-fast на пустой DOMAIN: prod-режиму домен обязателен — Caddy строит
# публичный site-address из него (Let's Encrypt / маршрутизация), а пустой DOMAIN
# молча маскировался дефолтом localhost. Проверяем ПОСЛЕ загрузки .env в обеих
# prod-ветках (стек и --host). Для локальной проверки стека задайте DOMAIN=localhost.
require_domain() {
  if [[ -z "${DOMAIN:-}" ]]; then
    echo "Ошибка: DOMAIN обязателен для prod — укажите домен в .env;" >&2
    echo "  для локальной проверки стека задайте DOMAIN=localhost" >&2
    exit 1
  fi
}

# Fail-fast ACME_EMAIL: для боевого домена (не
# localhost) Let's Encrypt требует email для уведомлений об истечении
# сертификата. В Caddyfile добавлен fallback admin@localhost — но лишь чтобы
# парсер не падал при пустой переменной; молчаливый fallback в проде недопустим.
# Для localhost работает local CA — email не нужен. Вызывается ТОЛЬКО в
# prod-ветке стека (prepare_prod_stack): prod --host Caddy не запускает.
require_acme_email() {
  if [[ -n "${DOMAIN:-}" && "${DOMAIN}" != "localhost" && -z "${ACME_EMAIL:-}" ]]; then
    echo "Ошибка: ACME_EMAIL обязателен для prod-домена '${DOMAIN}' — Let's Encrypt" >&2
    echo "  требует email для уведомлений об истечении сертификата. Добавьте" >&2
    echo "  ACME_EMAIL=you@example.com в .env; для локальной проверки стека" >&2
    echo "  используйте DOMAIN=localhost (local CA, email не нужен)." >&2
    exit 1
  fi
}

# Маппинг POSTGRES_* (переменные compose) -> DATABASE_* (переменные приложения),
# если явные DATABASE_* не заданы. Гарантирует, что приложение и БД
# используют одни и те же креденшелы (в т.ч. кастомные из .env).
# Аргумент $1 — порт БД (по умолчанию POSTGRES_HOST_PORT/5432).
map_db_credentials() {
  local pg_port="${1:-${POSTGRES_HOST_PORT:-5432}}"
  export DATABASE_URL="${DATABASE_URL:-jdbc:postgresql://localhost:${pg_port}/${POSTGRES_DB:-birthday}}"
  export DATABASE_USER="${DATABASE_USER:-${POSTGRES_USER:-postgres}}"
  export DATABASE_PASSWORD="${DATABASE_PASSWORD:-${POSTGRES_PASSWORD:-postgres}}"
}

# dev-оверрайды: прямой HTTP (без Caddy) -> insecure-куки; почта stub по умолчанию
dev_env_overrides() {
  export SESSION_COOKIE_SECURE=false
  export APP_EMAIL_PROVIDER="${APP_EMAIL_PROVIDER:-stub}"
  export APP_BASE_URL="${APP_BASE_URL:-http://localhost:${SERVER_PORT:-8080}}"
}

prepare_dev() {
  # Явный DATABASE_URL — используем как есть (пользователь сам указал, где БД)
  if [[ -n "${DATABASE_URL:-}" ]]; then
    log "DATABASE_URL задан явно — использую его, локальный PostgreSQL не поднимаю"
    map_db_credentials
    dev_env_overrides
    return
  fi

  local pg_port="" cid="" host_port=""

  # 1. Наш dev-db контейнер уже запущен — берём его ФАКТИЧЕСкий опубликованный порт
  if command -v docker >/dev/null 2>&1; then
    cid="$(docker ps --filter name=birthday-dev-db --filter status=running -q 2>/dev/null | head -n1 || true)"
    if [[ -n "$cid" ]]; then
      host_port="$(docker port "$cid" 5432/tcp 2>/dev/null | head -n1 | sed -E 's/.*://' || true)"
      if [[ -n "$host_port" ]]; then
        pg_port="$host_port"
        log "dev-БД birthday-dev-db уже запущена — использую порт ${pg_port}"
      fi
    fi
  fi

  # 2. Выбор порта: явный POSTGRES_HOST_PORT — строго; иначе авто-поиск свободного
  #    (5432/5433 могли быть заняты postgres'ом ДРУГИХ проектов на этой машине)
  if [[ -z "$pg_port" ]]; then
    if [[ -n "${POSTGRES_HOST_PORT:-}" ]]; then
      if nc -z localhost "$POSTGRES_HOST_PORT" 2>/dev/null; then
        echo "Ошибка: порт ${POSTGRES_HOST_PORT} (POSTGRES_HOST_PORT) занят другим процессом." >&2
        echo "  Освободите его или уберите POSTGRES_HOST_PORT — тогда порт выбрался бы автоматически." >&2
        exit 1
      fi
      pg_port="$POSTGRES_HOST_PORT"
    else
      local p found=""
      for p in $(seq 5432 5462); do
        if ! nc -z localhost "$p" 2>/dev/null; then
          found="$p"
          break
        fi
      done
      if [[ -z "$found" ]]; then
        echo "Ошибка: нет свободного порта в диапазоне 5432..5462." >&2
        echo "  Освободите порт или задайте POSTGRES_HOST_PORT/DATABASE_URL." >&2
        exit 1
      fi
      pg_port="$found"
      if [[ "$pg_port" != "5432" ]]; then
        log "Порт 5432 занят другим процессом — выбрал свободный порт ${pg_port} для dev-БД"
      fi
    fi
  fi

  # 3. Поднимаем dev-БД на выбранном порту (--wait: ждём прохождения healthcheck'а,
  #    чтобы приложение не стартовало до готовности postgres)
  if command -v docker >/dev/null 2>&1; then
    log "Поднимаю PostgreSQL на localhost:${pg_port} (docker/docker-compose.dev-db.yml)"
    if ! POSTGRES_HOST_PORT="$pg_port" docker compose -p birthday-dev-db \
         -f docker/docker-compose.dev-db.yml up -d --wait postgres; then
      log "ВНИМАНИЕ: не удалось поднять PostgreSQL через docker compose —"
      log "убедитесь, что БД доступна по jdbc:postgresql://localhost:${pg_port}/${POSTGRES_DB:-birthday}"
    fi
  else
    log "ВНИМАНИЕ: docker не найден — убедитесь, что PostgreSQL запущен и доступен на порту ${pg_port}"
  fi

  map_db_credentials "$pg_port"
  dev_env_overrides
}

# Продакшен jar'ом на хосте (prod --host): БД внешняя, ничего не поднимаем.
prepare_prod_host() {
  map_db_credentials

  export SESSION_COOKIE_SECURE="${SESSION_COOKIE_SECURE:-true}"
  export APP_BASE_URL="${APP_BASE_URL:-https://${DOMAIN:-localhost}}"

  # SMTP — только если MAIL_HOST задан; иначе stub (не стартуем с пустым SMTP)
  if [[ -n "${MAIL_HOST:-}" ]]; then
    export APP_EMAIL_PROVIDER="${APP_EMAIL_PROVIDER:-smtp}"
  else
    export APP_EMAIL_PROVIDER="${APP_EMAIL_PROVIDER:-stub}"
  fi

  log "Прод-режим (jar на хосте): БД должна уже существовать;"
  log "полный стек в Docker — scripts/run.sh prod (make run-prod)"
}

# Продакшен полный стек в Docker (prod, по умолчанию): хостовый JDK не нужен.
prepare_prod_stack() {
  if ! command -v docker >/dev/null 2>&1; then
    echo "Ошибка: docker не найден — prod-стек работает в Docker." >&2
    echo "  Установка: https://docs.docker.com/engine/install/" >&2
    echo "  Либо jar'ом на хосте: scripts/run.sh prod --host" >&2
    exit 1
  fi
  if ! docker info >/dev/null 2>&1; then
    echo "Ошибка: docker демон не запущен (colima start / sudo systemctl start docker)." >&2
    exit 1
  fi

  load_env_file
  require_domain
  require_acme_email
  log "Полный стек: Caddy (HTTPS) + app + PostgreSQL (docker-compose.yml)"
  log "Caddyfile: ${CADDYFILE:-./docker/Caddyfile} (из .env); DOMAIN=${DOMAIN:-localhost}"

  # APP_IMAGE задана — деплой из ГОТОВОГО образа GHCR (CI-релизы): pull вместо
  # пересборки из исходников. Пусто — локальная сборка образов на месте
  # (первый запуск долгий: сборка + скачивание).
  # --wait: ждём, пока все сервисы поднимутся/станут healthy (у postgres есть healthcheck)
  local compose_up=(up -d --wait)
  if [[ -n "${APP_IMAGE:-}" ]]; then
    log "APP_IMAGE=${APP_IMAGE} — тяну готовые образы (без пересборки)"
    if ! docker compose pull; then
      log "Не удалось скачать образы — проверь APP_IMAGE и docker login ghcr.io"
      log "(для приватного GHCR нужен PAT с read:packages; см. README «CI/CD и релизы»)"
      exit 1
    fi
  else
    log "Собираю образы и поднимаю стек (первый запуск долгий: сборка + скачивание)..."
    compose_up+=(--build)
  fi

  if ! docker compose "${compose_up[@]}"; then
    log "Стек не поднялся — последние логи app:"
    docker compose logs --tail=40 app || true
    exit 1
  fi

  docker compose ps

  # Best-effort health через Caddy (только для DOMAIN=localhost — у боевого домена
  # DNS может не резолвиться с самого сервера)
  if [[ "${DOMAIN:-localhost}" == "localhost" ]] && command -v curl >/dev/null 2>&1; then
    local i
    for i in $(seq 1 15); do
      if curl -sfk https://localhost/actuator/health >/dev/null 2>&1; then
        log "Health через Caddy (https://localhost): OK"
        break
      fi
      if [[ "$i" -eq 15 ]]; then
        log "Health по HTTPS не подтвердился — проверь: docker compose logs app"
      fi
      sleep 2
    done
  fi

  log "Стек поднят: https://${DOMAIN:-localhost} (работает в фоне;"
  log "остановить: make docker-down)"
}

# ---------- Сборка jar (если нет) ----------

find_jar() {
  # bootJar-артефакт без -plain-классификатора
  ls build/libs/*.jar 2>/dev/null | grep -v -e '-plain\.jar$' | head -n1 || true
}

build_jar() {
  # Gradle 9.9.4 + gradle-daemon-jvm.properties: демон сам стартует на JDK 21
  # (JAVA_HOME выше уже указывает на пригодный JDK, если системного не было)
  log "Собираю bootJar (без тестов; полная сборка с тестами — make build-prod)..."
  ./gradlew bootJar -x test
}

ensure_jar() {
  local jar
  jar="$(find_jar)"
  if [[ -z "$jar" ]]; then
    # stdout gradle и log-сообщений — в stderr, чтобы в stdout остался только путь к jar
    build_jar >&2
    jar="$(find_jar)"
  fi
  if [[ -z "$jar" ]]; then
    echo "Ошибка: не удалось найти или собрать build/libs/*.jar" >&2
    exit 1
  fi
  echo "$jar"
}

# ---------- Main ----------

case "$MODE" in
  dev)
    ensure_jdk
    load_env_file
    prepare_dev
    JAR="$(ensure_jar)"
    log "Хот-релоада нет (единая точка запуска). Live-разработка: make dev-db-up && ./gradlew bootRun"
    log "Запускаю ${JAR} (порт: ${SERVER_PORT:-8080}, JVM_opts: ${JAVA_OPTS:-<по умолчанию>})"
    # Намеренное word splitting: JAVA_OPTS может содержать несколько аргументов
    # shellcheck disable=SC2086
    exec java ${JAVA_OPTS:-} -jar "$JAR"
    ;;
  prod)
    if [[ "$VARIANT" == "--host" ]]; then
      ensure_jdk
      load_env_file
      require_domain
      prepare_prod_host
      JAR="$(ensure_jar)"
      log "Запускаю ${JAR} (порт: ${SERVER_PORT:-8080}, JVM_opts: ${JAVA_OPTS:-<по умолчанию>})"
      # shellcheck disable=SC2086
      exec java ${JAVA_OPTS:-} -jar "$JAR"
    else
      prepare_prod_stack
    fi
    ;;
esac