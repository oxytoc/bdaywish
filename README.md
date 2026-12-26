# Birthday App

Мультитенантный веб-сервис для учёта дней рождения коллег: опрос именинников «что хочешь»,
сбор средств через ответственного (treasurer), уведомлениями VK / Email.

> Статус: **заглушка (M0)** — каркас проекта (сборка, Docker, конфиги, структура пакетов).
> Подробный план написания кода — в **[PLAN.md](./PLAN.md)**.

## Стек

- Kotlin 2.2.0 · Java 21 (LTS) · Spring Boot 3.5.3 · Gradle 9.9.4 (wrapper)
- PostgreSQL 17 · Flyway
- Spring Security (сессии + CSRF) · Thymeleaf · HTMX · Tailwind/DaisyUI
- Docker Compose: Caddy (HTTPS) + app + PostgreSQL

## Структура

```
birthday-app/
├── build.gradle.kts / settings.gradle.kts   # сборка (Gradle 9.9.4 wrapper)
├── docker-compose.yml                        # Caddy + app + PostgreSQL
├── docker/
│   ├── Caddyfile                             # reverse_proxy + авто-TLS
│   └── Dockerfile                            # multi-stage сборка
├── src/main/kotlin/com/birthday/app/
│   ├── BirthdayAppApplication.kt             # точка входа (минимальная)
│   ├── config/ tenant/ user/ colleague/      # пакеты-домены (пустые, см. PLAN.md)
│   ├── birthday/ payment/ notification/ common/
├── src/main/resources/
│   ├── application.yml                       # конфиг
│   ├── templates/ static/                    # Thymeleaf / статика
│   └── db/migration/                         # Flyway-миграции (писать по PLAN.md §4)
├── PLAN.md                                   # план разработки (M1–M6)
└── README.md
```

## Быстрый старт (локально)

Требования: Docker + Docker Compose. JDK 21 и Gradle 9.9.4 зафиксированы в репозитории
(wrapper + toolchain + `gradle/gradle-daemon-jvm.properties`); JDK 21 при отсутствии
скачается автоматически (foojay) — `./gradlew`/`make` работают с любой системной Java 17–27.
На машине вообще без Java: `make setup` — сам установит JDK 21 (Adoptium Temurin в `.tools/jdk21`).

### Вариант A — всё в Docker (рекомендуется)
```bash
docker compose up --build
# или одной командой: make run-prod (= scripts/run.sh prod — сборка, up -d --build --wait, health-check)
```
- Приложение будет доступно через Caddy на `https://localhost` (локальный CA) или `http://localhost`.
- PostgreSQL наружу не проброшен (только внутренняя сеть).

### Вариант B — сборка/запуск на хост-машине (приложение без Docker)
```bash
make run-dev    # всё сразу: dev-БД (порт на хост), сборка bootJar, запуск с dev-настройками
```
Вручную:
```bash
make dev-db-up        # только PostgreSQL (docker/docker-compose.dev-db.yml, порт :5432)
./gradlew bootRun     # запуск приложения
```
> Основной `docker-compose.yml` намеренно НЕ пробрасывает порт БД на хост (внутренняя
> сеть) — для хостового запуска используйте `docker/docker-compose.dev-db.yml`
> (`make dev-db-up`); `make run-dev`/`scripts/run.sh` мапят креды `.env` в `DATABASE_*`
> автоматически. По **HTTP** Secure-куки не устанавливаются — для локального запуска
> задайте `SESSION_COOKIE_SECURE=false` (`make run-dev` делает это сам; в Docker за
> Caddy/HTTPS остаётся `true`). Переменные окружения — см. `.env` пример ниже.

## Переменные окружения (.env)

Создайте `.env` рядом с `docker-compose.yml` (не коммитить):
```env
# БД
POSTGRES_DB=birthday
POSTGRES_USER=postgres
POSTGRES_PASSWORD=change-me

# Домен для Caddy/Let's Encrypt (локально можно не задавать → localhost)
DOMAIN=localhost
ACME_EMAIL=you@example.com
# ACME_EMAIL ОБЯЗАТЕЛЕН для реального prod-домена (Let's Encrypt шлёт
# уведомления об истечении сертификата; scripts/run.sh prod fail-fast при пустом
# ACME_EMAIL для не-localhost домена); для localhost не нужен (local CA).

# Сессии (false для локального bootRun по HTTP, true за Caddy/HTTPS)
SESSION_COOKIE_SECURE=true

# Email (SMTP) — реальная доставка приглашений/уведомлений
MAIL_HOST=
MAIL_PORT=587
MAIL_USERNAME=
MAIL_PASSWORD=
MAIL_FROM=
# APP_EMAIL_PROVIDER=smtp   # Gmail: 587/STARTTLS; Яндекс: 465 + MAIL_SSL_ENABLE=true
# (подробности и пароли приложений — в .env.example)

# VK (токен сообщества)
VK_COMMUNITY_TOKEN=

# Шифрование реквизитов at-rest (M6): ключ AES-256-GCM, openssl rand -base64 32.
# Обязателен под prod (fail-fast на старте); в dev пусто — шифрование выключено.
APP_ENCRYPTION_KEY=
```

## Проверка работоспособности каркаса

```bash
./gradlew compileKotlin   # компиляция (БД не нужна)
./gradlew bootRun         # запуск (нужен PostgreSQL)
curl http://localhost:8080/actuator/health
```

## Тесты

```bash
./gradlew test
```

Тесты запускаются через Testcontainers (реальный PostgreSQL) — **нужен Docker-демон**:

- **Docker Desktop** — дополнительные настройки не нужны.
- **Colima (macOS)** — укажите сокет Docker через переменные окружения:
  ```bash
  export DOCKER_HOST=unix:///Users/<user>/.colima/default/docker.sock
  export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
  ```

> ✅ Версии зафиксированы в репозитории: Gradle 9.9.4 (wrapper), JDK 21 (toolchain +
> Gradle-демон через `gradle/gradle-daemon-jvm.properties`). Голый `./gradlew` работает
> с любой системной Java 17–27 (включая 25/26): демон сам стартует на JDK 21, а foojay
> при отсутствии авто-скачает Temurin 21 в `~/.gradle/jdks/...`.

## Бэкапы

Шифрованные дампы PostgreSQL (`scripts/backup.sh`, PLAN §5 M6 / §13.12):
`pg_dump -Fc` → `openssl enc -aes-256-cbc -pbkdf2` → `backups/birthday-<timestamp>.dump.enc`.
Retention — авто-удаление копий старше `BACKUP_RETENTION_DAYS` дней (default 30;
диапазон 14–30 — Политика конфиденциальности, 152-ФЗ).

```bash
# 1. Ключ шифрования — ОБЯЗАТЕЛЕН (без него скрипт падает). Сгенерируйте и добавьте в .env:
openssl rand -base64 32   # → BACKUP_ENCRYPTION_KEY=... в .env

# 2. Бэкап (дамп + шифрование + retention старых копий)
make backup               # = scripts/backup.sh backup

# 3. Проверка восстановления: дешифровка → восстановление во ВРЕМЕННУЮ scratch-БД
#    → проверка читаемости → удаление scratch. Боевые данные НЕ затрагиваются.
make backup-restore-test  # = scripts/backup.sh restore-test
```

**Регулярность (cron):** настройте сами, например ежедневно в 03:00:

```cron
0 3 * * * cd /opt/birthday-app && scripts/backup.sh backup >> backups/backup.log 2>&1
```

(`BACKUP_ENCRYPTION_KEY` подхватывается из `.env`; каталог `backups/` — в `.gitignore`.)

**Аварийное восстановление** (перетирает целевую БД `POSTGRES_DB`):

```bash
scripts/backup.sh restore backups/birthday-<timestamp>.dump.enc
```

Переопределения (env или `.env`): `BACKUP_DIR` (default `./backups`),
`BACKUP_RETENTION_DAYS` (default 30), `BACKUP_PG_CONTAINER` — контейнер PostgreSQL,
если стек работает не через основной `docker-compose.yml` (например, dev-db compose).
Внутри контейнера PostgreSQL соединение идёт по локальному сокету — пароль не нужен.

## Дальше

Смотрите [PLAN.md](./PLAN.md) — там схема БД (§4), этапы M1–M6 (§5),
сценарии (§6), безопасность (§7), интеграции VK/Email (§8–9), открытые вопросы (§13).