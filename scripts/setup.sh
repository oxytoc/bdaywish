#!/usr/bin/env bash
# ============================================================
# Birthday App — подготовка системы (идемпотентно, можно перезапускать).
#
# Что делает:
#   1. JDK 21 (LTS): если системной java ≥21 нет, а в .tools/jdk21 и gradle-кэше
#      (~/.gradle/jdks) её тоже нет — скачивает Adoptium Temurin 21
#      в .tools/jdk21 (локально для проекта, в .gitignore).
#   2. Проверяет Docker + Compose-плагин + демон (нужны для контейнеров:
#      prod-стек, dev-БД, тесты).
#   3. Печатает сводку и следующие шаги.
#
# Запуск: bash scripts/setup.sh   (или: make setup)
# В CI это может быть первый шаг: make ci-setup.
# ============================================================
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_ROOT"

ok()   { printf '  ✅ %s\n' "$*"; }
warn() { printf '  ⚠️  %s\n' "$*"; }
info() { printf '  •  %s\n' "$*"; }

echo "== Birthday App — подготовка системы =="

# ---------- 1. JDK 21 ----------
echo ""
echo "[1/2] JDK 21 (LTS)"
if JDK_HOME_21="$(bash scripts/jdk.sh ensure)"; then
  if [[ -n "$JDK_HOME_21" ]]; then
    ok "JDK 21 готова: ${JDK_HOME_21}"
    info "java: $("$JDK_HOME_21/bin/java" -version 2>&1 | head -n1)"
  else
    ok "Системная java ≥21 — устанавливать ничего не нужно:"
    info "$(java -version 2>&1 | head -n1)"
  fi
else
  echo "  ❌ Не удалось обеспечить JDK 21 (см. вывод выше)." >&2
  exit 1
fi

# ---------- 2. Docker ----------
echo ""
echo "[2/2] Docker (для контейнеров: prod-стек, dev-БД, тесты)"
if command -v docker >/dev/null 2>&1; then
  if docker compose version >/dev/null 2>&1; then
    ok "docker compose: $(docker compose version --short 2>/dev/null || echo 'плагин есть')"
  else
    warn "docker CLI есть, но compose-плагин не найден"
  fi
  if docker info >/dev/null 2>&1; then
    ok "docker демон: работает"
  else
    warn "docker демон не запущен — запусти: colima start (Colima) / sudo systemctl start docker (Linux)"
  fi
else
  warn "docker не найден — нужен для: make run-prod (стек), make dev-db-up, ./gradlew test"
  info "установка: https://docs.docker.com/engine/install/ (macOS: Colima/OrbStack/Docker Desktop)"
  info "или запускай приложение без контейнеров: scripts/run.sh dev / prod --host (БД внешняя)"
fi

# ---------- Сводка ----------
echo ""
echo "== Готово. Дальше =="
echo "  make run-dev        — приложение в dev-режиме (jar на хосте + контейнер dev-БД)"
echo "  make run-prod       — полный стек в Docker (Caddy + app + PostgreSQL)"
echo "  ./gradlew bootRun   — хот-релоад / live-разработка (БД: make dev-db-up)"
echo "  make help           — все цели"