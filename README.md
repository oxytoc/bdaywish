# BdayWish

Мультитенантный веб-сервис для учёта дней рождения коллег: опрос именинников «что хочешь»,
сбор средств через ответственного (treasurer), уведомлениями VK / Email.

## Стек

- Kotlin 2.2.0 · Java 21 (LTS) · Spring Boot 3.5.16 · Gradle 9.9.4 (wrapper)
- PostgreSQL 17 · Flyway
- Spring Security (сессии + CSRF) · Thymeleaf · HTMX · Tailwind/DaisyUI
- Docker Compose: Caddy (HTTPS) + app + PostgreSQL

## Возможности

### Команды и коллеги

- **Workspace (команда):** создание, переключение активного workspace (navbar, возврат в контекст
  текущей страницы), удаление с каскадом.
- **Настройки команды (ADMIN):** название, таймзона, окна вишлиста/сбора, сумма по умолчанию,
  treasurer по умолчанию, реквизиты СБП (телефон с маской `+7 (___) ___-__-__`), invite-код
  (показать/скопировать/ротация).
- **Коллеги:** CRUD, CSV-импорт, email-инвайт (одноразовый токен, TTL 7 дней, повторная отправка).
- **Присоединение:** по invite-коду (`/join` — код + ДР + согласие на обработку ПДн) либо
  claim-flow `/invite/{token}` (коллега ставит пароль, опционально привязывает VK, даёт согласие — 152-ФЗ).
- **Управление командой:** ручная синхронизация дней рождения, передача прав администратора
  (с гардом «последний ADMIN»).

### Дни рождения и события

- События ДР со статусной моделью `UPCOMING → WISH_REQUESTED → WISH_RECEIVED → FUNDRAISING → COMPLETED`;
  автосоздание cron'ом, ручное создание, циклы (новый год — новое событие).
- **Per-workspace TZ:** окна и «утреннее» время считаются в таймзоне команды, БД хранит UTC.
- **Anti-spoiler (оба пути):** именинник не видит своё активное событие в списках/статусах;
  ADMIN-именинник может назначить treasurer своего события без спойлерных данных
  («управление ≠ просмотр»).

### Вишлист

- Публичная форма `/wish/{token}`: magic_token (≥128 бит, TTL, **одноразовый** — гасится после
  сохранения пожелания).
- Предупреждающий баннер при открытии в чужой аутентифицированной сессии (публичность ссылки
  сохраняется — коллега может быть без аккаунта).
- Self-service «запросить новую ссылку» + повторная отправка ссылки админом.

### Сбор средств

- Treasurer назначается ADMIN'ом (в т.ч. админом-именинником через нейтральный блок); сбор
  стартует **сразу** после вишлиста/назначения treasurer при наступившем окне (cron — страховка).
- Реквизиты — перевод по телефону СБП (+ банк), шифрование at-rest (AES-256-GCM).
- Взносы `PENDING → SENT → CONFIRMED`: плательщик отмечает перевод на публичной `/pay/{token}`
  («Я перевёл»), treasurer подтверждает в таблице сбора; treasurer получает уведомление об отметке.
- Плательщик видит взносы в блоке **«Мои взносы»** на дашборде; treasurer/ADMIN — таблицу сбора
  (напомнить плательщику, изменение суммы, audit-поля).

### Уведомления

- **Outbox** (`notification_logs`) с идемпотентностью `(event, member, type, remind_no)`;
  sender с ретраями/backoff (1м/5м/15м/60м/240м); после исчерпания попыток VK-запись
  переписывается на Email (fallback), Email-запись — терминальная ошибка.
- Каналы: **Email** (SMTP/stub) и **VK** (общее сообщество сервиса, `vk_messages_allowed`).
- Типы: `WISH_REQUEST`, `FUNDRAISING_START`, `PAYMENT_REMINDER`, `TRANSFER_SENT`.
- Cron дней рождения с per-workspace TZ и «утренним» окном; PostgreSQL advisory-локи
  защищают от параллельного прогона нескольких инстансов.

### Админ-панель (SUPERADMIN, `/admin`)

- **Настройки Email/VK:** хранятся зашифрованными (AES-256-GCM, ключ `APP_ENCRYPTION_KEY`),
  секреты — write-only (не рендерятся в HTML), настройки БД перекрывают env;
  кнопки «отправить тестовое письмо/сообщение».
- **Планировщик:** cron-выражение, «утренний» час, вкл/выкл — динамическое перепланирование
  без рестарта приложения.
- **Журнал уведомлений:** таблица outbox с фильтрами, повторная отправка для записей в ERROR.
- **Обзор и аудит:** счётчики (users/workspaces/events/contributions), статус интеграций,
  аудит изменений настроек (кто/когда/что, без значений секретов).

### Аккаунт и безопасность

- Регистрация (BCrypt, согласие 152-ФЗ), вход (серверные сессии + CSRF), подтверждение email
  (публичный повтор без логина, anti-enumeration), сброс пароля, rate-limit публичных форм.
- Профиль: имя, смена email (повторная верификация), смена пароля (инвалидация остальных сессий),
  привязка VK, удаление аккаунта (подтверждение паролем).
- Изоляция по `workspace_id` на уровне репозиториев (RLS не используется); CSP + SRI для CDN;
  HSTS и secure-cookie в проде; кастомные страницы ошибок 403/404/429/500 (без стектрейсов).
- 152-ФЗ: публичные `/privacy` и `/terms`, минимизация ПДн, РФ-хостинг, шифрованные бэкапы
  (retention 14–30 дней).

## Структура

```
bdaywish/
├── build.gradle.kts / settings.gradle.kts   # сборка (Gradle 9.9.4 wrapper)
├── docker-compose.yml                        # Caddy + app + PostgreSQL
├── docker/
│   ├── Caddyfile / Caddyfile.dev             # reverse_proxy + TLS (prod / localhost)
│   ├── Dockerfile                            # multi-stage сборка
│   ├── Dockerfile.backup                     # sidecar авто-бэкапов (dcron + pg_dump)
│   └── backup-entrypoint.sh                 # entrypoint sidecar'а (BACKUP_ENABLED/CRON/ON_STARTUP)
├── src/main/kotlin/com/birthday/app/
│   ├── config/                              # Security, планировщик, rate-limit, шифрование, свойства
│   ├── common/                              # исключения, утилиты, токены, шифрование
│   ├── user/                                # User, auth, верификация, reset, профиль
│   ├── tenant/                              # Workspace, Membership, роли, join по коду
│   ├── colleague/                           # WorkspaceMember, claim-flow, CSV, VK
│   ├── birthday/                            # BirthdayEvent, циклы, magic_token, вишлист, cron
│   ├── payment/                             # Contribution, /pay, подтверждение, реквизиты СБП
│   ├── notification/                        # диспетчер, каналы Email/VK, outbox
│   ├── admin/                               # админ-панель (SUPERADMIN): настройки, cron, журнал
│   └── legal/                               # /privacy, /terms
├── src/main/resources/
│   ├── application.yml                      # конфиг
│   ├── templates/                           # Thymeleaf: layouts/ shared/ auth/ public/ user/ admin/
│   ├── static/js/                           # CSRF-HTMX, маски, a11y (без inline-скриптов)
│   └── db/migration/                        # Flyway V1–V12
├── scripts/                                 # run.sh, backup.sh, load-test.py, jdk.sh
├── PLAN.md                                  # план (v4: архив M0–M6, этапы M7–M12)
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

## Деплой на сервер / в облако

### Вариант 1 — из готового образа GHCR (рекомендуется для прода, без пересборки)

CI (`.github/workflows/release.yml`) на публикацию GitHub Release:
1. прогоняет тесты и собирает деплой-бандл `bdaywish-deploy-<версия>.tar.gz`
   (compose + scripts + docker-конфиги, БЕЗ исходников и jar);
2. собирает Docker-образ из `docker/Dockerfile` и публикует в GHCR:
   `ghcr.io/<owner>/<repo>:<tag>` (тег релиза) + `:latest`;
3. прикрепляет бандл к релизу как asset.

**Первичная настройка сервера** (однократно):

```bash
# 1. PAT: GitHub → Settings → Developer settings → Personal access tokens:
#    classic — scopes `read:packages` (pull образа) + `repo` (скачивание релизов gh).
# 2. Логин в GHCR (для приватного репозитория):
echo "$CR_PAT" | docker login ghcr.io -u <owner> --password-stdin
# 3. Скачать деплой-бандл из релиза и распаковать:
gh release download --repo <owner>/<repo> --pattern 'bdaywish-deploy-*.tar.gz'
tar xzf bdaywish-deploy-*.tar.gz && cd bdaywish-deploy-*
cp .env.example .env   # DOMAIN, ACME_EMAIL, POSTGRES_*, MAIL_*, APP_ENCRYPTION_KEY, BACKUP_ENCRYPTION_KEY
# 4. Запуск из готового образа (без пересборки):
APP_IMAGE=ghcr.io/<owner>/<repo>:v1.0.0 docker compose up -d
#    (или одной командой: APP_IMAGE=ghcr.io/<owner>/<repo>:v1.0.0 scripts/run.sh prod —
#     при заданном APP_IMAGE run.sh делает pull вместо build)
```

**Обновление** (новый релиз):

```bash
APP_IMAGE=ghcr.io/<owner>/<repo>:v1.1.0 docker compose pull app
APP_IMAGE=ghcr.io/<owner>/<repo>:v1.1.0 docker compose up -d
# бэкап при старте: BACKUP_ON_STARTUP=true docker compose up -d (или до обновления)
```

### Вариант 2 — сборка на сервере из исходников (dist-архив)

`make dist` собирает `build/distribution/bdaywish-dist-<версия>.tgz`:
bootJar + `scripts/` + `docker/` + `src/` + compose-конфиги (`.env` и `.git` не
входят — секреты на сервере задаются отдельно). На сервере:

```bash
scp build/distribution/bdaywish-dist-*.tgz server:/opt/ && ssh server
cd /opt && tar xzf bdaywish-dist-*.tgz && cd bdaywish-*
cp .env.example .env   # заполнить: DOMAIN, ACME_EMAIL, POSTGRES_*, MAIL_*, APP_ENCRYPTION_KEY, BACKUP_ENCRYPTION_KEY
scripts/run.sh prod    # полный стек в Docker (хостовый JDK не нужен; бэкапы — см. «Бэкапы»)
# либо jar'ом на хосте (внешняя БД): scripts/run.sh prod --host
```

Локально проверить деплой-бандл GHCR-релиза: `make release-bundle` →
`build/distribution/bdaywish-deploy-<версия>.tar.gz`.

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

# SUPERADMIN — email учётки, которой при старте проставляется флаг супер-админа
# (доступ к админ-панели /admin: настройки Email/VK, планировщик, журнал уведомлений).
# Пусто — флаг не проставляется (выдаётся вручную в БД).
APP_SUPERADMIN_EMAIL=

# Внешний базис ссылок в уведомлениях (прод: https://{домен}); дефолт — http://localhost:8080
APP_BASE_URL=

# Футер: разработчик (имя/email) — публичные страницы
# APP_DEVELOPER_NAME=
# APP_DEVELOPER_EMAIL=

# Шифрование реквизитов at-rest (M6): ключ AES-256-GCM, openssl rand -base64 32.
# Обязателен под prod (fail-fast на старте); в dev пусто — шифрование выключено.
APP_ENCRYPTION_KEY=
```

## Проверка работоспособности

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

## Нагрузочное тестирование

**Назначение:** smoke ключевых HTTP-сценариев (PLAN §5 M6) — короткая проверка
отзывчивости живого приложения с умеренными дефолтами (N=100 запросов, C=5
воркеров). Это НЕ полноценное нагрузочное тестирование и НЕ ddos.

Скрипт `scripts/load-test.py` — только stdlib Python 3 (без зависимостей).
Фазы:

- **anonymous** (по умолчанию): GET `/login`, `/js/csrf-htmx.js`,
  `/js/confirm-forms.js`, `/verify-email` (без токена — страница ошибки, HTTP 200);
- **authenticated** (`--authenticated --email … --password …`): ОДИН `POST /login`
  с CSRF из формы, затем N× `GET /dashboard` с сессией (POST не повторяется —
  на нём rate-limit);
- **token-страницы** (`--wish-token` / `--pay-token` или env `LOAD_WISH_TOKEN` /
  `LOAD_PAY_TOKEN`): GET `/wish/{token}` и `/pay/{token}` с бюджетом 8 запросов
  на эндпоинт — в пределах rate-limit 10/мин на IP. Без токенов фаза
  пропускается с пометкой.

Запуск (приложение должно быть поднято, например `make run-dev`):

```bash
make load-test                          # anonymous, N=100 C=5 (URL/REQUESTS/CONCURRENCY переопределяются)
python3 scripts/load-test.py --url http://localhost:8080 --requests 200 --concurrency 10
python3 scripts/load-test.py --authenticated --skip-anonymous \
    --email admin@example.com --password 'secret'
LOAD_WISH_TOKEN=… LOAD_PAY_TOKEN=… python3 scripts/load-test.py
```

Пример вывода (smoke N=100, C=5, `--authenticated`, токен-страница `--wish-token`;
реальный прогон 26.12.2026, localhost + Colima):

```
health: GET http://localhost:8080/actuator/health → 200

--- Фаза: anonymous (4 эндпоинтов) ---
  /login                             n=25   ok=25   err=0   min/avg/p95 = 2/16/110 мс
  /js/csrf-htmx.js                   n=25   ok=25   err=0   min/avg/p95 = 1/2/2 мс
  /js/confirm-forms.js               n=25   ok=25   err=0   min/avg/p95 = 1/2/2 мс
  /verify-email                      n=25   ok=25   err=0   min/avg/p95 = 2/11/103 мс
  Итого фазы: total=100 ok=100 errors=0 (0.0%) | elapsed=0.2s | rps=644.3 | min/avg/p95 = 1/8/5 мс

--- Фаза: authenticated (POST /login ×1 → GET /dashboard ×N) ---
  login: POST /login → 302 за 183 мс (сессия установлена)
  GET /dashboard                    n=100  ok=100  err=0   min/avg/p95 = 8/15/19 мс
  Итого фазы: total=100 ok=100 errors=0 | elapsed=0.3s | rps=336.8

--- Фаза: token-страницы (/wish/<magic_token>) ---
  /wish/<magic_token>               n=8    ok=8    err=0   min/avg/p95 = 4/9/13 мс
  Итого фазы: total=8 ok=8 errors=0 (0.0%) | elapsed=0.0s | rps=451.2 | min/avg/p95 = 4/9/13 мс

ИТОГ: total=208 ok=208 errors=0 error-rate=0.0% (порог 5%) → PASS
```

> Хвосты p95 (~100 мс) на /login и /verify-email — артефакт холодного старта
> Thymeleaf на первых запросах, не деградация под нагрузкой.

Выход: 0 — error-rate ≤ порога (`--max-error-rate`, default 5%); 1 — выше порога;
2 — ошибка запуска (приложение недоступно / логин не прошёл).

> **Вне scope MVP:** полноценное нагрузочное тестирование (k6/JMeter, длительные
> прогоны, profiling, деградация под нагрузкой) — возможный следующий шаг после
> MVP; smoke-скрипт покрывает только проверку ключевых сценариев.

## Бэкапы

Шифрованные дампы PostgreSQL (`scripts/backup.sh`, PLAN §5 M6 / §13.12):
`pg_dump -Fc` → `openssl enc -aes-256-cbc -pbkdf2` → `backups/birthday-<timestamp>.dump.enc`.
Retention — авто-удаление копий старше `BACKUP_RETENTION_DAYS` дней (по умолчанию 30;
рекомендуемый диапазон 14–30 — см. Политику конфиденциальности, 152-ФЗ; вне диапазона
скрипт предупреждает, но продолжает работу).

```bash
# 1. Ключ шифрования — ОБЯЗАТЕЛЕН (без него скрипт падает). Сгенерируйте и добавьте в .env:
openssl rand -base64 32   # → BACKUP_ENCRYPTION_KEY=... в .env

# 2. Бэкап (дамп + шифрование + retention старых копий)
make backup               # = scripts/backup.sh backup

# 3. Проверка восстановления: дешифровка → восстановление во ВРЕМЕННУЮ scratch-БД
#    → проверка читаемости → удаление scratch. Боевые данные НЕ затрагиваются.
make backup-restore-test  # = scripts/backup.sh restore-test
```

**Регулярность:**

- **Docker-стек (`make run-prod` / `scripts/run.sh prod`)** — автоматическая:
  sidecar-сервис `backup` (`docker/Dockerfile.backup`) держит внутри `dcron` и
  снимает шифрованный дамп по расписанию; хостовый cron НЕ нужен. Флаги в `.env`:

  | Переменная | Default | Что делает |
  |---|---|---|
  | `BACKUP_ENABLED` | `true` | `false` — контейнер бэкапов простаивает |
  | `BACKUP_CRON` | `0 3 * * *` | cron-выражение запуска (ежедневно в 03:00) |
  | `BACKUP_ON_STARTUP` | `false` | `true` — бэкап сразу при старте контейнера |
  | `BACKUP_RETENTION_DAYS` | `30` | срок хранения копий (14–30) |

  Дампы кладутся в `./backups` (на хосте). Логи: `make backup-logs`
  (`docker compose logs -f backup`).
- **jar на хосте (`prod --host`)** — настройте cron на сервере сами, например
  ежедневно в 03:00:

  ```cron
  0 3 * * * cd /opt/bdaywish && scripts/backup.sh backup >> backups/backup.log 2>&1
  ```

(`BACKUP_ENCRYPTION_KEY` подхватывается из `.env`; каталог `backups/` — в `.gitignore`.)

**Аварийное восстановление** (перетирает целевую БД `POSTGRES_DB`):

```bash
scripts/backup.sh restore backups/birthday-<timestamp>.dump.enc
```

Переопределения (env или `.env`): `BACKUP_DIR` (default `./backups`),
`BACKUP_RETENTION_DAYS` (default 30), `BACKUP_MODE` (`docker` — default, через
`docker exec`; `direct` — pg_dump/psql по сети `PGHOST/PGPORT/PGPASSWORD`, так
работает sidecar-сервис `backup`), `BACKUP_PG_CONTAINER` — контейнер PostgreSQL,
если стек работает не через основной `docker-compose.yml` (например, dev-db compose).
В docker-режиме внутри контейнера PostgreSQL соединение идёт по локальному сокету —
пароль не нужен.

## Транспорт пароля

Пароль при регистрации/входе передаётся form POST; защита транспорта:

- **Прод — TLS через Caddy** (`docker/Caddyfile`): автоматический HTTPS (Let's Encrypt),
  заголовок `Strict-Transport-Security: max-age=31536000; includeSubDomains` — браузер
  принудительно ходит только по HTTPS год. `preload` НЕ добавлен осознанно: inclusion в
  список preload — необратимая регистрация (снятие — месяцы), для проекта без зафиксированного
  боевого домена она не оправдана; при появлении стабильного домена можно добавить отдельно.
- **Secure-cookie**: `SESSION_COOKIE_SECURE=true` по умолчанию (`application.yml`,
  `docker-compose.yml`) — cookie сессии ставится только по HTTPS. Dev-скрипты (`scripts/run.sh dev`,
  прямой HTTP :8080) выставляют `SESSION_COOKIE_SECURE=false` — иначе сессия по HTTP не работала бы.
- **Forwarded-заголовки**: `server.forward-headers-strategy: native` — Tomcat (RemoteIpValve)
  обрабатывает `X-Forwarded-Proto`/`X-Forwarded-For` от Caddy (снаружи — HTTPS), а имя хоста
  приходит из заголовка `Host`, который Caddy проксирует как есть; поэтому редиректы и
  абсолютные ссылки (письма, `/wish/{token}`) строятся по внешнему HTTPS/домену, а не по
  внутреннему HTTP :8080. Выбран `native`: Caddy отдаёт стандартный набор X-Forwarded-*,
  отдельный `ForwardedHeaderFilter` (`framework`) дублировал бы обработку.
- **На сервере пароль никогда не хранится в открытом виде** — BCrypt (`BCryptPasswordEncoder`,
 cost 10, соль на каждый пароль).
- **Клиентское хэширование НЕ внедряется** (решение PLAN §13.20): хэш становится
  пароль-эквивалентом (получив его, логиниться можно без исходного пароля — выигрыша поверх TLS
  нет), а серверный BCrypt-контракт ломается (соль/стоимость уезжают на клиент).
  При настаивании на «не передавать открытый пароль» — обсуждать SRP/PAKE отдельно (вне MVP).
- **Dev по HTTP** — только локальная разработка (`make run-dev` / `bootRun`). Локальный
  полный стек с TLS — существующая возможность: `make run-prod` (Caddy поднимает HTTPS
  на localhost через свою локальную CA).

## РФ-хостинг и правовые документы

**Локализация ПДн (ст. 18 152-ФЗ).** Прод-развёртывание — на серверах **на территории РФ**
(РФ-датацентр; PLAN §12): база данных PostgreSQL и приложение размещаются у
провайдера [УКАЗАТЬ: провайдер хостинга]. Трансграничная передача ПДн не осуществляется.
Конкретный провайдер хостинга на момент M6b3b НЕ выбран — зафиксировать в [УКАЗАТЬ] до прода.

**Email-провайдер (PLAN §9).** Для доставки писем (инвайты, вишлист, напоминания) —
**провайдер с присутствием в РФ**: Unisender Go / DashaMail / Mailopost / Яндекс 360 для бизнеса
(транзакционные SMTP/API). Для домена обязательны **SPF, DKIM, DMARC** — иначе письма со
ссылками уходят в спам на Mail.ru/Яндексе. Настройки — `MAIL_HOST/PORT/USERNAME/PASSWORD` +
`MAIL_FROM` через env (см. «Переменные окружения» выше).

**Шифрование и бэкапы.** Реквизиты платежей шифруются at-rest (AES-256-GCM, ключ `APP_ENCRYPTION_KEY`
в env). Регулярные дампы БД — шифрованные (`scripts/backup.sh`, см. «Бэкапы» выше), retention —
авто-удаление копий старше `BACKUP_RETENTION_DAYS` дней (**по умолчанию 30; рекомендуемый
диапазон 14–30**; см. Политику конфиденциальности, 152-ФЗ).

**Правовые документы — ЧЕРНОВИКИ (M6b3b).** Публичные страницы:
- `/privacy` — Политика конфиденциальности (152-ФЗ: состав данных, цели, основания — согласие
  регистрации + claim-согласие коллеги по `/invite/{token}` + аттестация админа, локализация,
  защита, cookie только технические, сроки/удаление/бэкапы, права субъекта);
- `/terms` — Условия использования (предмет; **сервис платежи НЕ обрабатывает** — переводы
  напрямую по реквизитам treasurer'а; роли; допустимое использование; «как есть» без SLA;
  применимое право РФ).

Страницы публичны (SecurityConfig permitAll, точные матчеры); ссылка на политику — рядом с
чекбоксом согласия на /register, мини-футер — на /login и /register.

> **ДО БОЕВОЙ ЭКСПЛУАТАЦИИ:** документы содержат плейсхолдеры **[УКАЗАТЬ: ...]** (наименование/ИП,
> ИНН/ОГРН, адрес оператора; провайдер хостинга; email-провайдер; email для запросов субъектов ПДн;
> дата редакции) и требуют **юридической экспертизы**. Заполнить плейсхолдеры и провести юрэкспертизу
> — обязательный долг перед продакшеном (PLAN §5 M6, примечания M6b3b).
