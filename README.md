# Birthday App

Мультитенантный веб-сервис для учёта дней рождения коллег: опрос именинников «что хочешь»,
сбор средств через ответственного (treasurer), уведомлениями VK / Email.

> Статус: **заглушка (M0)** — каркас проекта (сборка, Docker, конфиги, структура пакетов).
> Подробный план написания кода — в **[PLAN.md](./PLAN.md)**.

## Стек

- Kotlin 2.2.0 · Java 21 · Spring Boot 3.5.3
- PostgreSQL 17 · Flyway
- Spring Security (сессии + CSRF) · Thymeleaf · HTMX · Tailwind/DaisyUI
- Docker Compose: Caddy (HTTPS) + app + PostgreSQL

## Структура

```
birthday-app/
├── build.gradle.kts / settings.gradle.kts   # сборка (Gradle 8.14 wrapper)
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

Требования: Docker + Docker Compose. Java 21 подтянется автоматически (toolchain + foojay),
если запускать без Docker.

### Вариант A — всё в Docker (рекомендуется)
```bash
docker compose up --build
```
- Приложение будет доступно через Caddy на `https://localhost` (локальный CA) или `http://localhost`.
- PostgreSQL наружу не проброшен (только внутренняя сеть).

### Вариант B — только сборка/запуск без Docker
```bash
./gradlew bootRun
```
Нужен поднятый PostgreSQL (или поднимите только его):
```bash
docker compose up -d postgres
```
> По **HTTP** Secure-куки не устанавливаются — для локального `bootRun` задайте
> `SESSION_COOKIE_SECURE=false` (в Docker за Caddy/HTTPS остаётся `true`).
> Переменные окружения — см. `.env` пример ниже.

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

# Сессии (false для локального bootRun по HTTP, true за Caddy/HTTPS)
SESSION_COOKIE_SECURE=true

# Email (SMTP)
MAIL_HOST=
MAIL_PORT=587
MAIL_USERNAME=
MAIL_PASSWORD=

# VK (токен сообщества)
VK_COMMUNITY_TOKEN=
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

> ⚠️ Голый `./gradlew` на JDK 26 (Homebrew) падает: Gradle 8.14 не парсит JavaVersion 26.
> в `~/.gradle/jdks/...`) — запускайте с `JAVA_HOME=<путь к JDK21>`.

## Дальше

Смотрите [PLAN.md](./PLAN.md) — там схема БД (§4), этапы M1–M6 (§5),
сценарии (§6), безопасность (§7), интеграции VK/Email (§8–9), открытые вопросы (§13).