# ============================================================
# BdayWish — сборка, запуск, Docker, CI/CD.
#
# Быстрый старт:
#   make help        — все цели
#   make setup       — подготовка системы: JDK 21 (авто-скачивание, если нет) + проверка Docker
#   make build-dev   — быстрая сборка под разработку (bootJar без тестов)
#   make run-dev     — приложение на хосте в dev-режиме (jar + контейнер dev-БД)
#   make build-prod  — полная сборка под прод (компиляция + тесты + bootJar)
#   make dist        — деплой-архив (bootJar + scripts + docker + конфиги) для
#                      облака/сервера: build/distribution/bdaywish-dist-*.tgz
#   make release-bundle — деплой-бандл ГОТОВОГО образа GHCR (compose + scripts
#                      + docker-конфиги, без src/jar): bdaywish-deploy-*.tar.gz
#   make run-prod    — полный стек в Docker (Caddy + app + PostgreSQL + backup)
#
# CI/CD: ci-setup (опционально) -> ci-build -> ci-test -> ci-run (RUN_MODE=dev|prod|'prod --host').
#
# Примечания:
#   * Версии зафиксированы в проекте: Gradle 9.9.4 (gradle/wrapper/), JDK 21 для
#     toolchain-сборки и Gradle-демона (build.gradle.kts + gradle/gradle-daemon-jvm.properties).
#     JDK 21 при отсутствии скачивается автоматически (foojay) — `./gradlew` работает
#     с любой системной Java 17–27, JAVA_HOME-костыли не нужны.
#   * Тесты (Testcontainers) требуют Docker-демон; для Colima на macOS
#     см. экспорт DOCKER_HOST/TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE в AGENTS.md.
# ============================================================

RUN_SCRIPT := scripts/run.sh

# Режим запуска для ci-run; переопределяется: make ci-run RUN_MODE=dev
RUN_MODE ?= prod

# Compose-файл и проект для dev-БД (порт на хост; основной compose БД не пробрасывает)
DEV_DB_COMPOSE := docker compose -p birthday-dev-db -f docker/docker-compose.dev-db.yml
DEV_DB_ENV_FLAG := $(if $(wildcard .env),--env-file .env,)

# JDK для бутстрапа Gradle-клиента: jdk.sh resolve печатает переопределение, только
# если системной java <17 нет/мало (тогда — JDK из .tools/jdk21 или gradle-кэша).
# Демон сам всегда на JDK 21 (gradle/gradle-daemon-jvm.properties); JDK 21 ставит
# `make setup` (scripts/setup.sh). resolve — без побочных эффектов, ничего не качает.
JDK21_HOME := $(shell bash scripts/jdk.sh resolve 2>/dev/null)
ifeq ($(strip $(JDK21_HOME)),)
GRADLEW := ./gradlew
else
GRADLEW := JAVA_HOME=$(JDK21_HOME) ./gradlew
endif

.DEFAULT_GOAL := help

.PHONY: help setup ci-setup \
        build-dev build-prod test clean dist release-bundle \
        run-dev run-prod run-prod-host dev-db-up dev-db-down \
        docker-build docker-up docker-down docker-logs docker-ps \
        backup backup-restore-test backup-logs load-test \
        ci-build ci-test ci-run ci-docker

# --------------------- Справка ---------------------

help: ## Показать доступные цели
	@grep -E '^[a-zA-Z_-]+:.*## ' $(MAKEFILE_LIST) | sort | \
	  awk -F '## ' '{ n = substr($$1, 1, index($$1, ":") - 1); printf "  %-14s %s\n", n, $$2 }'

# --------------------- Подготовка системы ---------------------

setup: ## Подготовка системы: JDK 21 (авто-скачивание в .tools/jdk21, если нет) + проверка Docker
	scripts/setup.sh

# --------------------- Сборка ---------------------

build-dev: ## Быстрая сборка под dev: bootJar без тестов
	$(GRADLEW) bootJar -x test

build-prod: ## Полная сборка под prod: компиляция + тесты + bootJar (нужен Docker для Testcontainers)
	$(GRADLEW) build

test: ## Тесты (Testcontainers; для Colima на macOS см. AGENTS.md)
	$(GRADLEW) test

clean: ## Очистить артефакты сборки
	$(GRADLEW) clean

dist: ## Деплой-архив build/distribution/bdaywish-dist-<версия>.tgz (bootJar + scripts + docker + конфиги)
	$(GRADLEW) dist

release-bundle: ## Деплой-бандл GHCR-образа build/distribution/bdaywish-deploy-<версия>.tar.gz (compose + scripts + docker-конфиги, без src/jar)
	$(GRADLEW) releaseBundle

# --------------------- Запуск на машине (scripts/run.sh) ---------------------

run-dev: ## Запустить приложение в dev-режиме: jar на хосте + контейнер PostgreSQL, stub-почта, HTTP :8080
	$(RUN_SCRIPT) dev

run-prod: ## Продакшен-запуск: полный стек в Docker (Caddy + app + PostgreSQL; up --wait, затем возврат)
	$(RUN_SCRIPT) prod

run-prod-host: ## Продакшен jar'ом на хосте (без Docker-стека; БД внешняя, JDK 21 авто-ставится)
	$(RUN_SCRIPT) prod --host

dev-db-up: ## Поднять только PostgreSQL для хостового dev-режима (make run-dev)
	$(DEV_DB_COMPOSE) $(DEV_DB_ENV_FLAG) up -d

dev-db-down: ## Остановить PostgreSQL dev-режима (данные тома сохранить; для сброса — down -v вручную)
	$(DEV_DB_COMPOSE) $(DEV_DB_ENV_FLAG) down

# --------------------- Docker: полный стек (Caddy + app + PostgreSQL) ---------------------

docker-build: ## Собрать Docker-образ приложения
	docker compose build

docker-up: ## Поднять полный стек (какой Caddyfile — из CADDYFILE в .env: dev/prod)
	docker compose up -d --build

docker-down: ## Остановить полный стек
	docker compose down

docker-logs: ## Логи контейнера app
	docker compose logs -f app

docker-ps: ## Статус контейнеров стека
	docker compose ps

# --------------------- Бэкапы ---------------------
# Шифрованные дампы PostgreSQL: retention 14–30 дней,
# тест восстановления в scratch-БД без касания боевых данных.
# Нужна BACKUP_ENCRYPTION_KEY в .env (генерация: openssl rand -base64 32).

backup: ## Зашифрованный бэкап PostgreSQL в ./backups (+ retention старых копий)
	scripts/backup.sh backup

backup-restore-test: ## Проверка бэкапа: восстановление в временную scratch-БД + читаемость (боевые данные не трогаются)
	scripts/backup.sh restore-test

backup-logs: ## Логи sidecar-контейнера авто-бэкапов (docker compose logs -f backup)
	docker compose logs -f backup

# --------------------- Нагрузочный smoke ---------------------
# Короткая проверка отзывчивости ключевых HTTP-сценариев на живом приложении.
# По умолчанию — anonymous
# сценарии (N=100, C=5); authenticated/токен-страницы — аргументами скрипта.

LOAD_URL ?= http://localhost:8080
LOAD_REQUESTS ?= 100
LOAD_CONCURRENCY ?= 5

load-test: ## Нагрузочный smoke: python3 scripts/load-test.py (URL/REQUESTS/CONCURRENCY переопределяются)
	python3 scripts/load-test.py --url $(LOAD_URL) --requests $(LOAD_REQUESTS) --concurrency $(LOAD_CONCURRENCY)

# --------------------- CI/CD ---------------------
# Рекомендуемый порядок: ci-setup (опционально) -> ci-build (quality gate) -> ci-test -> ci-run.
# В пайплайне зафиксируйте JDK 21 (setup-java и т.п.) и Docker для Testcontainers.
# ci-run: RUN_MODE=dev — приложение в foreground; RUN_MODE=prod — деплой стека в Docker;
# RUN_MODE="prod --host" — jar на хосте.

ci-setup: ## CI: подготовка системы (идемпотентна; на раннерах с готовыми JDK/Docker — фактически no-op)
	scripts/setup.sh

ci-build: ## CI: чистая сборка с тестами (полный quality gate)
	$(GRADLEW) clean build

ci-test: ## CI: только тесты
	$(GRADLEW) test

ci-run: ## CI: запуск приложения (RUN_MODE=dev|prod|'prod --host'; prod деплоит стек в Docker и возвращает управление)
	$(RUN_SCRIPT) $(RUN_MODE)

ci-docker: ## CI: собрать и поднять полный стек в Docker (образ собирает Gradle внутри контейнера на JDK 21)
	docker compose up -d --build