# PLAN.md — Birthday App: план разработки

> Документ-план для написания кода. В репозитории сейчас только заглушка (M0):
> сборка, конфиги, Docker, структура пакетов и минимальная точка входа.
> Вся бизнес-логика пишется вручную по этапам M1–M6 ниже.
>
> **Версия плана: 2** — учтено критичное ревью архитектуры (циклический FK, идемпотентность
> уведомлений, anti-spoiler для залогиненного именинника, CSRF-заголовок, SSRF/вебхук, 152-ФЗ,
> password reset, rate limiting, outbox уведомлений). Вебхук из MVP убран — остаются Email + VK.

---

## 0. Что уже готово (M0 — каркас)

- `build.gradle.kts` / `settings.gradle.kts` — Kotlin 2.2.0, Spring Boot 3.5.3, Java 21 (toolchain + авто-загрузка JDK через foojay), Gradle wrapper 8.14.
- `docker-compose.yml` — три контейнера: **Caddy** (HTTPS, порты 80/443) + **app** (внутренний HTTP :8080) + **PostgreSQL** (только внутренняя сеть).
- `docker/Caddyfile` (прод, авто Let's Encrypt) и `docker/Caddyfile.dev` (локальная разработка, явные сертификаты из `certs/`).
- `docker/Dockerfile` — multi-stage сборка (temurin JDK → JRE).
- `certs/` + `scripts/generate-dev-certs.sh` — локальные dev TLS-сертификаты; пути к ним в `.env` (`TLS_CERT_FILE`/`TLS_KEY_FILE`).
- `application.yml` — datasource/Flyway/JPA/Mail/сессии (`forward-headers-strategy: native`); `secure`-кука вынесена в `${SESSION_COOKIE_SECURE:true}`.
- Структура пакетов (package-by-feature) — каталоги заведены, пока пустые.
- `BirthdayAppApplication.kt` — минимальная точка входа (единственный .kt-файл).

**Цель M0 → M1:** убедиться, что проект компилируется и стартовал (с поднятым Postgres).
**Задача M0:** добавить smoke-тест `contextLoads()` (иначе «проект стартовал» ничем не подтверждено).

---

## 1. Продукт и цели

Мультитенантный сервис учёта дней рождения коллег:

- Админ создаёт **workspace** (команду) и список **members** (колег с ДР, контактами и каналами связи).
- За `ask_wish_days_before` (по умолч. 21) имениннику отправляется вопрос «что хочешь» (**VK или Email**) со ссылкой на вишлист-форму по `magic_token` (без логина).
- За `start_fundraising_days_before` (по умолч. 7) запускается сбор: создаются `contributions` для всех, кроме именинника; всем уходит памятка с реквизитами ответственного.
- Коллеги жмут «Я перевёл» (HTMX), ответственный за сбор подтверждает → статус `CONFIRMED`.
- После ДР событие завершается (`COMPLETED`) и в следующем году создаётся заново.

Ключевые свойства: полная изоляция данных по `workspace_id`, **anti-spoiler** (именинник не видит сбор на себя — в том числе если он залогинен), сбор средств через ручного ответственного (treasurer) с реквизитами, соответствие 152-ФЗ.

> **Каналы уведомлений в MVP: Email + VK.** Вебхук отложен (см. §13) — не реализовывать в M1–M6.

---

## 2. Технологический стек (подтверждён)

| Слой | Технологии |
|---|---|
| Язык / рантайм | Kotlin 2.2.0, Java 21 (LTS) |
| Фреймворк | Spring Boot 3.5.z (Web, Data JPA, Security, Mail, Validation, Thymeleaf, Actuator) |
| БД | PostgreSQL 17 + Flyway (SQL-миграции) |
| Авторизация | Серверные сессии + встроенный CSRF Spring Security (без JWT/CORS) |
| Сессии | in-memory (M1) → `spring-session-jdbc` при переходе к нескольким инстансам (M6) |
| Фронтенд | Thymeleaf + HTMX + Tailwind CSS + DaisyUI |
| Планировщик | `@Scheduled` (+ ShedLock/advisory lock при нескольких инстансах) |
| Интеграции | Email (SMTP), VK (Community API) |
| Инфраструктура | Docker Compose: Caddy + app + PostgreSQL |

> **Версии:** зафиксировать актуальный патч линейки Spring Boot 3.5.z на старте и планировать
> миграцию на 4.0.x; добавить CI (compile+test) и dependabot/renovate — см. §5 M6 и §11.

---

## 3. Структура проекта (package-by-feature)

```
com.birthday.app
├── BirthdayAppApplication.kt   # точка входа (готово)
├── config/        # SecurityConfig, WebConfig, ThymeleafConfig, SchedulerConfig, свойства (@ConfigurationProperties)
├── common/        # исключения, утилиты, базовые DTO, генератор токенов, enum'ы
├── user/          # User (учётка), регистрация, вход, подтверждение email, password reset, согласия (152-ФЗ)
├── tenant/        # Workspace, Membership, invite_code, роли, изоляция по workspace_id
├── colleague/     # WorkspaceMember (коллеги): CRUD, контакты, каналы, привязка user_id (claim-flow)
├── birthday/      # BirthdayEvent, циклы, magic_token (+ expiry), вишлист-формы, статусы
├── payment/       # Contribution, статусы взносов, «Я перевёл», подтверждение ответственным, audit
└── notification/  # Диспетчер + каналы EmailChannel, VkChannel (общий интерфейс NotificationChannel), NotificationLog (outbox)
```

В каждом пакете (по мере реализации): `controller/`, `service/`, `repository/`, `model/` (entity), `dto/`.
Ресурсы: `templates/` (Thymeleaf), `static/` (css/js), `db/migration/` (Flyway SQL).

---

## 4. База данных (Flyway-миграции)

Каталог: `src/main/resources/db/migration/`. Разбивка миграций (с учётом исправлений ревью):

- `V1__users.sql`
- `V2__workspaces.sql` — **без FK на `workspace_members`** (см. примечание о цикле ниже)
- `V3__workspace_members.sql` — создаёт таблицу и **в конце** добавляет FK `workspaces.default_treasurer_member_id`
- `V4__auth_tokens.sql` — токены подтверждения email и сброса пароля
- `V5__birthday_events.sql`
- `V6__contributions.sql`
- `V7__notification_logs.sql`

> **Разрыв циклического FK.** `workspaces.default_treasurer_member_id → workspace_members`, а
> `workspace_members.workspace_id → workspaces`. Поэтому в `V2` колонка `default_treasurer_member_id`
> создаётся как `bigint null` **без** FK, а сам FK добавляется через `ALTER TABLE` **в конце `V3`**
> (когда `workspace_members` уже существует). Дополнительно на уровне приложения проверять, что
> treasurer принадлежит тому же workspace.

> После `V1` переключить `spring.jpa.hibernate.ddl-auto` с `none` на `validate` — **это отдельная
> задача в M1** (легко забыть; добавить в чек-лист).

### 4.1. `users` — учётные записи
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| email | varchar unique not null | логин |
| password_hash | varchar not null | argon2id* / bcrypt |
| full_name | varchar | |
| email_verified | boolean default false | подтверждение email |
| consent_given_at | timestamptz | согласие на обработку ПДн (152-ФЗ) |
| created_at | timestamptz default now() | |

> \* argon2id в Spring Security требует **Bouncy Castle** (`org.bouncycastle:bcprov-jdk18on`) в
> зависимостях; bcrypt работает «из коробки». Выбрать осознанно (см. §13).

### 4.2. `workspaces` — команды
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| name | varchar not null | |
| invite_code | varchar unique not null | код/ссылка приглашения |
| default_amount | integer default 500 | сумма сбора, ₽ |
| ask_wish_days_before | integer default 21 | за сколько дней спрашивать wish |
| start_fundraising_days_before | integer default 7 | за сколько дней запускать сбор |
| default_treasurer_member_id | bigint null | FK добавляется в конце V3 (разрыв цикла) |
| payment_method_type | enum (PHONE_SBP, CARD) | |
| payment_account | varchar | телефон СБП **или маска карты** (см. примечание о PAN) |
| payment_bank_name | varchar | банк + получатель |
| created_at | timestamptz default now() | |

> **Реквизиты = чувствительные ПДн.** Не хранить полный номер карты (PAN) — это втягивает проект в
> область **PCI DSS**. Для `CARD` хранить только последние 4 цифры + банк; для `PHONE_SBP` — номер
> телефона. `payment_account`/`payment_bank_name`/`custom_payment_details` — **шифровать at-rest**
> (см. §7). Вебхук-поле (`webhook_url`) в MVP убрано.

### 4.3. `workspace_members` — коллеги
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| workspace_id | bigint FK→workspaces not null **ON DELETE CASCADE** | изоляция |
| user_id | bigint FK→users null | null, если завели до регистрации |
| display_name | varchar not null | |
| role | enum (ADMIN, MEMBER) default MEMBER | |
| birth_date | date not null | |
| email | varchar null | канал Email |
| vk_user_id | bigint null | канал VK |
| vk_messages_allowed | boolean default false | разрешил ли сообщения от сообщества |
| notify_channels | text[] default '{}' | явный выбор каналов (EMAIL/VK); валидировать по наличию контактов |
| created_at | timestamptz default now() | |

Индексы: `(workspace_id)`, частичный `(workspace_id, user_id) where user_id not null`.
`notify_channels` — тип `text[]` (решение принято; альтернатива jsonb не используется).

### 4.4. `birthday_events` — конкретный ДР в году
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| workspace_id | bigint FK→workspaces not null **ON DELETE CASCADE** | |
| birthday_member_id | bigint FK→workspace_members not null **ON DELETE CASCADE** | именинник |
| treasurer_member_id | bigint FK→workspace_members null | ответственный за сбор; см. примечание о null |
| custom_payment_details | jsonb null | реквизиты для этого сбора (переопределение, шифровать) |
| event_date | date not null | дата ДР этого года |
| status | enum (WISH_REQUESTED, WISH_RECEIVED, FUNDRAISING, COMPLETED) | |
| wish_type | enum (GIFT, MONEY, NONE) null | |
| wish_text | text null | описание подарка/ссылка |
| magic_token | varchar unique not null | секретный токен вишлист-формы |
| magic_token_expires_at | timestamptz not null | **обязательный TTL** (см. §7) |
| created_at / updated_at | timestamptz | |

Уникальность: `(birthday_member_id, event_date)` — один event на ДР в год.
Индексы: `(workspace_id)`, `(event_date)`, `(status)`.

> **treasurer_member_id может быть null** (не назначен / ушёл). Поведение сбора в этом случае
> должно быть определено: запретить запуск FUNDRAISING без treasurer'а с понятной ошибкой админу
> (не «тихо» блокировать сбор). Зафиксировать в M5.

### 4.5. `contributions` — взносы
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| event_id | bigint FK→birthday_events not null **ON DELETE CASCADE** | |
| payer_member_id | bigint FK→workspace_members not null **ON DELETE CASCADE** | кто сдаёт |
| amount | integer not null | |
| status | enum (PENDING, SENT, CONFIRMED) default PENDING | |
| updated_at | timestamptz | |

Уникальность: `(event_id, payer_member_id)`. Индекс `(event_id)`.
**Audit:** для «денежной» сущности добавить историю статусов (кто/когда подтвердил) — отдельная
таблица `contribution_audit` или поля `confirmed_by`/`confirmed_at` (см. §13).

### 4.6. `notification_logs` — outbox + защита от дублей
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| event_id | bigint FK→birthday_events | |
| member_id | bigint FK→workspace_members | получатель |
| channel | enum (EMAIL, VK) | вебхук отложен |
| type | varchar | WISH_REQUEST / FUNDRAISING_START / PAYMENT_REMINDER |
| remind_no | integer default 0 | 0 — первичная, 1..N — повторы-напоминания |
| status | enum (PENDING, SENT, ERROR) | outbox: сначала PENDING в той же транзакции, потом отправка |
| attempts | integer default 0 | счётчик попыток |
| next_retry_at | timestamptz null | когда следующая попытка (backoff) |
| error_message | text null | |
| created_at / sent_at | timestamptz | |

**Ключ идемпотентности:** unique `(event_id, member_id, type, remind_no)`.
Раньше был `(event_id, member_id, type)` — это **ломало повторные напоминания** (M5). Добавлен
`remind_no`: первичное уведомление `remind_no=0`, каждое следующее напоминание — следующий номер,
поэтому дубли одного и того же напоминания невозможны, а серия напоминаний работает.

> **Outbox-паттерн:** запись `status=PENDING` создаётся **в той же транзакции**, что и событие/взнос;
> отдельный sender читает PENDING/ERROR с `next_retry_at <= now()` и отправляет с ретраями и backoff.
> Это делает отправку атомарной с созданием сущности и даёт ретраи (обещаны в M4).

### 4.7. `auth_tokens` — токены email-верификации и сброса пароля
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| user_id | bigint FK→users not null **ON DELETE CASCADE** | |
| type | enum (EMAIL_VERIFY, PASSWORD_RESET) | |
| token_hash | varchar not null | **хэш токена**, не открытый токен |
| expires_at | timestamptz not null | TTL |
| used_at | timestamptz null | одноразовость |
| created_at | timestamptz default now() | |

Индекс: `(user_id, type)`. Открытый токен уходит только в письме; в БД — хэш.

> **Каскады (сводно):** `workspaces → workspace_members → birthday_events → contributions` и
> `users → auth_tokens` — `ON DELETE CASCADE`. Удаление workspace сносит все данные команды (это же
> механизм 152-ФЗ «удалить по запросу»). Судьба глобальных `users` и бэкапов — см. §7 и §13.

---

## 5. Этапы разработки (M1–M6)

### M0 — дообязать каркас
- [ ] Smoke-тест `contextLoads()` в `src/test` (подтверждение, что контекст стартует).
- [ ] (опц.) ktlint/detekt + `.editorconfig`.

### M1 — Авторизация + Workspace + изоляция данных
- [ ] `config/SecurityConfig`: серверные сессии, CSRF, логин/выход, страницы `/login`.
- [ ] **CSRF для HTMX:** дефолтный `CookieCsrfTokenRepository` → cookie `XSRF-TOKEN`, заголовок
      **`X-XSRF-TOKEN`** (настроить HTMX/мета-тег accordingly). Не `X-CSRF-TOKEN`.
- [ ] `user/`: регистрация (email + пароль + галочка согласия 152-ФЗ), `email_verified`,
      подтверждение email (токен из `auth_tokens`).
- [ ] **Password reset** («забыл пароль») — токен из `auth_tokens`, форма сброса. (Отсутствовал в плане раньше.)
- [ ] `tenant/`: `Workspace`, `Membership`, создание команды, генерация `invite_code`, роли ADMIN/MEMBER.
- [ ] Изоляция: во всех запросах проверить принадлежность к `workspace_id` текущего пользователя.
      PostgreSQL RLS — как второй слой (решение: сразу или позже — §13).
- [ ] **Rate limiting** (Bucket4j или фильтр) на регистрацию, логин, `/wish/{token}` — с конкретной задачей здесь.
- [ ] Хранение текущего workspace в сессии (или выбор workspace для пользователя с несколькими командами).
- [ ] Переключить `ddl-auto: none → validate` после первых миграций.
- [ ] Тесты: регистрация, вход, password reset, создание workspace, доступ к чужому workspace → 403.

### M2 — Коллеги (workspace_members)
- [ ] `colleague/`: CRUD коллеги (имя, ДР, email, vk_user_id, каналы).
- [ ] **Claim-flow + основание обработки ПДн коллеги:** заранее заведённый member (user_id=null)
      регистрируется по `invite_code`/ссылке и «забирает» запись; **на этом шаге коллега даёт согласие
      на обработку своих ПДн** (иначе админ вносит чужие ПДн без основания — см. §7, 152-ФЗ).
- [ ] Импорт из CSV — формат, валидация, лимиты (не «опционально вообще», а с описанием).
- [ ] Валидация ДР (в т.ч. 29 февраля), нормализация контактов.
- [ ] Тесты: CRUD, claim-flow, изоляция.

### M3 — Birthday events + вишлист-формы
- [ ] `birthday/`: создание `BirthdayEvent`, расчёт `event_date` на текущий год.
- [ ] Генерация `magic_token` (криптостойкий, ≥128 бит, уникальный) + **`magic_token_expires_at` (обязательно)**.
- [ ] Публичный контроллер `/wish/{token}` (БЕЗ логина): выбор `wish_type` (GIFT/MONEY/NONE) + `wish_text`, HTMX; **rate-limit** на эндпоинт.
- [ ] Статусы: WISH_REQUESTED → WISH_RECEIVED. Проверка срока токена.
- [ ] **Anti-spoiler (оба пути):** (a) по `magic_token` — только своя форма; (b) **залогиненный
      именинник не видит своё активное событие** в дашборде/списках — исключать на уровне сервисного
      слоя, не только UI. (Ревью: раньше покрыт только путь токена.)
- [ ] Тесты: доступ по токену, истечение токена, сохранение вишлиста, anti-spoiler (оба пути).

### M4 — Уведомления (Email + VK) + крон
- [ ] `notification/`: диспетчер `NotificationDispatcher` + каналы `EmailChannel`, `VkChannel`
      (общий интерфейс `NotificationChannel`). **Вебхук не реализуем (отложен).**
- [ ] `notification_logs` как **outbox**: PENDING в той же транзакции → sender с ретраями/backoff
      (`attempts`, `next_retry_at`). Идемпотентность по `(event_id, member_id, type, remind_no)`.
- [ ] `config/SchedulerConfig` + `@EnableScheduling`: ежедневная задача.
- [ ] Логика крона — **оконная, не равенство** (см. §10): `days_until <= N` и нет подходящего event.
- [ ] VK: `messages.send`, проверка `vk_messages_allowed`, fallback на Email (см. §8).
- [ ] Тесты: диспетчер, идемпотентность/окно крона, выбор канала, fallback, ретраи.

### M5 — Сборы (contributions)
- [ ] `payment/`: создание взносов для всех членов команды, кроме именинника, на `default_amount` (или кастом события).
- [ ] Поведение при `treasurer_member_id = null` — понятная ошибка админу, не тихая блокировка.
- [ ] HTMX-кнопка «Я перевёл» → PENDING → SENT (мгновенное обновление таблицы).
- [ ] Подтверждение treasurer'ом: SENT → CONFIRMED (+ audit: кто/когда).
- [ ] Таблица сбора для treasurer, бейджи статусов (DaisyUI).
- [ ] **Flow для незарегистрированных members** (не могут нажать «Я перевёл» без сессии) — решить:
      отметка от treasurer'а или magic-ссылка на отметку взноса (§13).
- [ ] Напоминания несдавшим — повторные `PAYMENT_REMINDER` с увеличением `remind_no`.
- [ ] Тесты: создание взносов, переходы статусов, права (только treasurer подтверждает), audit.

### M6 — Циклы, надёжность, полировка, деплой
- [ ] После `event_date` → COMPLETED; новый event на следующий год.
- [ ] **ShedLock / advisory lock** (или явная фиксация single-instance) — иначе при нескольких инстансах гонки при создании events/contributions.
- [ ] `spring-session-jdbc` (или осознанный отказ от persistence сессий).
- [ ] Удаление workspace и всех данных (152-ФЗ); судьба `users` + retention бэкапов (§7).
- [ ] Бэкапы БД + тест восстановления из бэкапа; мониторинг (Actuator health + логи).
- [ ] **CI** (compile+test на PR) + dependabot/renovate; обновить Boot до актуального патча, спланировать 4.0.x.
- [ ] Политику конфиденциальности + условия использования; **РФ-хостинг** (локализация ПДн, §12).
- [ ] Инфраструктура-гигиена: non-root в Dockerfile, `restart: unless-stopped`, split сетей (frontend/backend), healthcheck app, `certs/` в `.dockerignore`, fail-fast на пустой `DOMAIN`, CSP-заголовок.
- [ ] Нагрузочное/интеграционное тестирование ключевых сценариев.

---

## 6. Ключевые сценарии (data flows) — реализация

### Сценарий 1: настройка команды админом
- `WorkspaceService.create()` → создать workspace, сгенерировать `invite_code`.
- Админ добавляет members, выбирает `default_treasurer_member_id`, заполняет реквизиты
  (`payment_method_type`, `payment_account` — без полного PAN, `payment_bank_name`).
- Если у самого treasurer скоро ДР — в карточке события переопределить `treasurer_member_id` и `custom_payment_details`.

### Сценарий 2: опрос именинника (за 2–3 недели)
1. Cron находит именинников по **окну**: `days_until <= ask_wish_days_before` и нет активного/завершённого event за этот год.
2. Создаёт `birthday_event` (status=WISH_REQUESTED), генерит `magic_token` + `magic_token_expires_at`.
3. Отправляет сообщение (**VK если `vk_messages_allowed`, иначе Email**) со ссылкой `https://{domain}/wish/{magic_token}` (outbox PENDING → отправка).
4. Именинник открывает ссылку без логина, выбирает GIFT (текст/ссылка) или MONEY, сохраняет → WISH_RECEIVED. Проверка срока токена.

### Сценарий 3: сбор средств (за неделю)
1. Cron переводит event в FUNDRAISING, создаёт `contributions` для всех members кроме именинника.
2. Уведомление всем (кроме именинника): «Через неделю ДР у X. Он выбрал: [подарок/деньгами]. Скидываемся по {amount} ₽. Реквизиты: {payment_details}. Отметить перевод: [ссылка]».
3. Коллега жмёт HTMX «Я перевёл» → contribution.status=SENT.
4. Treasurer видит таблицу, жмёт «Подтвердить» → CONFIRMED (зелёный бейдж, audit).

---

## 7. Безопасность (чеклист)

- **Сессии + CSRF:** серверные сессии; CSRF-токен в Thymeleaf-формах. Для HTMX — дефолтный
  `CookieCsrfTokenRepository` использует cookie `XSRF-TOKEN` и заголовок **`X-XSRF-TOKEN`**
  (настроить HTMX-конфиг/мета-тег). *(Раньше в плане был неверный `X-CSRF-TOKEN` → 403.)*
- **Изоляция workspace:** каждый запрос к event/member/contribution проверяет `workspace_id`
  текущего пользователя. Второй слой — PostgreSQL RLS (роль приложения не-superuser +
  `SET app.workspace_id` + Hibernate-интерцептор); решить: сразу или позже (§13).
- **Anti-spoiler (оба пути):** (a) доступ по `magic_token` — только своя вишлист-форма;
  (b) **залогиненный именинник не видит своё активное событие** в дашборде/списках/статусах взносов.
  Проверять на уровне сервисов и шаблонов, покрыть тестами.
- **magic_token:** криптостойкий (≥128 бит), уникальный; **обязательный TTL** (`magic_token_expires_at`,
  напр. до `event_date + N дней`); **rate-limit** на `/wish/{token}` (публичный эндпоинт, токен утекает
  через ссылки/логи/историю браузера).
- **Пароли:** argon2id (нужен Bouncy Castle) или bcrypt; никогда в открытом виде.
- **Password reset:** обязательный поток для публичного сервиса (через `auth_tokens`, хэш токена, TTL, одноразовость).
- **Реквизиты/платежи:** не хранить полный PAN карты (PCI DSS) — только маска/последние 4 + банк или телефон СБП;
  `payment_account`/`payment_bank_name`/`custom_payment_details` шифровать at-rest.
- **152-ФЗ (ПДн):**
  - согласие при регистрации админа (`consent_given_at`);
  - **основание обработки ПДн коллег** — админ вносит чужие ПДн (email/телефон/vk_id); нужен механизм
    подтверждения коллегой (claim-flow по ссылке с галочкой согласия), иначе обработка без основания;
  - **локализация:** запись/систематизация ПДн граждан РФ — на серверах в РФ (ст. 18 152-ФЗ) → РФ-хостинг (§12);
  - удаление по запросу: workspace → cascade всех данных; определить судьбу глобальных `users`
    и **retention бэкапов** (удалённые данные живут в дампах);
  - отзыв согласия + процесс уточнения/блокировки ПДн; маскирование ПДн в логах приложения.
- **Rate limiting:** на регистрацию, логин, отправку уведомлений, публичные формы (`/wish/{token}`) — Bucket4j/фильтр, задача в M1.
- **Валидация:** все входные данные на бэкенде (`jakarta.validation`), не доверять фронту.
- **Секреты:** токены VK/SMTP только через env; при хранении в БД — шифровать.
- **Webhook/SSRF:** вебхук из MVP убран, поэтому SSRF-вектор сейчас не актуален. Если вернёте вебхук —
  обязательно: только https, блокировка приватных диапазонов и metadata `169.254.169.254`, HMAC-подпись payload.

---

## 8. Интеграция VK

- Создать сообщество (паблик) ВКонтакте, получить **token сообщества** с правами на сообщения (`community` + `messages`).
- Отправка: `messages.send` с `user_id` получателя и текстом (ссылка на вишлист-форму).
- **Ограничение VK:** сообщество не может писать пользователю, если тот не разрешил сообщения от сообщества:
  - хранить флаг `vk_messages_allowed` у member;
  - в онбординге коллег — шаг «разрешить сообщения от сообщества» (ссылка-приглашение + инструкция);
  - если отправка не удалась (или флаг false) — **fallback на Email**.
- API-версию хранить в конфиге (`vk.api-version`).
- Мультитенантность: общее сообщество сервиса (маршрутизация по workspace) vs своё на команду.
  Для старта — общее сообщество + fallback на Email проще (§13).

---

## 9. Интеграция Email

- SMTP через провайдера с хорошей доставляемостью в РФ (или свой SMTP с SPF/DKIM/DMARC).
- `spring.mail.*` через env (`MAIL_HOST/PORT/USERNAME/PASSWORD`); добавить явный `MAIL_FROM`.
- Шаблоны писем (Thymeleaf email): вишлист-приглашение, памятка о сборе, напоминания, подтверждение email, сброс пароля.
- Письмо содержит персональную ссылку `https://{domain}/wish/{magic_token}`.
- Логировать отправку в `notification_logs` (channel=EMAIL, outbox).

---

## 10. Планировщик (@Scheduled)

- `@EnableScheduling` + ежедневная задача. **Важно:** TZ контейнера = UTC, поэтому cron `0 0 9 * * *` — это 12:00 МСК. Явно задать TZ или учитывать смещение.
- Для каждого workspace: вычислить `event_date` на текущий год для каждого member.
- **Оконная логика вместо равенства** (иначе при падении/деплое в «тот самый день» event не создастся):
  - если `days_until <= ask_wish_days_before` и нет активного/завершённого event за год → создать event + отправить вишлист;
  - если `days_until <= start_fundraising_days_before` и статус не FUNDRAISING → перевести + создать contributions + разослать.
- **Идемпотентность:** `notification_logs` по `(event_id, member_id, type, remind_no)`; event один на `(member, year)`.
- **Несколько инстансов:** `@Scheduled` без блокировки → гонки. Использовать ShedLock / advisory lock
  или явно зафиксировать single-instance (см. M6).
- Часовой пояс: per-workspace TZ (влияет на «за N дней») — решение в §13.

---

## 11. Тестирование

- **Unit**: сервисы (оконная логика крона, расчёт взносов, выбор канала, anti-spoiler оба пути, идемпотентность, outbox/ретраи).
- **Интеграционные**: Testcontainers + PostgreSQL (реальная БД), репозитории, контроллеры (MockMvc), Flyway-миграции, RLS (если включён).
- **E2E ключевых сценариев**: настройка команды → опрос именинника → сбор → подтверждение.
- Безопасность: изоляция workspace (чужие данные → 403), anti-spoiler (залогиненный именинник), CSRF (X-XSRF-TOKEN), истечение magic_token.
- **CI**: compile + test на PR; dependabot/renovate для зависимостей.
- Smoke-тест `contextLoads()` — в M0.

---

## 12. Деплой

- Локально: `docker compose up` (Caddy + app + Postgres на localhost) или `./gradlew bootRun` с отдельным Postgres.
  > Для `bootRun` по **HTTP** Secure-куки не ставятся — задайте `SESSION_COOKIE_SECURE=false`
  > (в Docker через Caddy/HTTPS остаётся `true`).
- Прод: облако с управляемым PostgreSQL; **РФ-датацентр (локализация ПДн, ст. 18 152-ФЗ)**; домен;
  `$DOMAIN` + `$ACME_EMAIL` для Caddy/Let's Encrypt; секреты (DB, Mail, VK) через env/secret-manager.
- `forward-headers-strategy: native` — приложение понимает HTTPS за Caddy и ставит Secure-куки.
- Бэкапы: volume PostgreSQL + регулярные дампы + **retention-политика** (учитывая удаление ПДн).
- Мониторинг: `/actuator/health`, логи, опционально метрики.

---

## 13. Открытые вопросы / решения

**Зафиксировано в этой версии плана:**
- ✅ Каналы MVP: **Email + VK**; вебхук отложен (не реализовывать в M1–M6).
- ✅ CSRF-заголовок: **`X-XSRF-TOKEN`** (дефолт `CookieCsrfTokenRepository`).
- ✅ Anti-spoiler покрывает **оба** пути (токен + залогиненный именинник).
- ✅ `magic_token` — обязательный TTL + rate-limit.
- ✅ Крон — оконная логика (`<= N`), не равенство.
- ✅ `notification_logs` — outbox + ключ идемпотентности с `remind_no`.
- ✅ Не хранить полный PAN карты; реквизиты шифровать.
- ✅ `notify_channels` — `text[]`.

**Ещё требует решения до/в ходе кода:**
1. **Claim-flow + согласие коллег:** точный сценарий регистрации заранее заведённого member'а и точка дачи согласия на ПДн (в M2).
2. **wish_type = NONE:** сбор не запускается? или «подарок-сюрприз»? (влияет на статусную модель — до M3).
3. **VK:** общее сообщество vs своё на команду (рекомендация: общее + fallback на Email).
4. **Email-провайдер:** с хорошей доставляемостью в РФ.
5. **Часовой пояс:** per-workspace TZ vs UTC с документированием (влияет на «за N дней»).
6. **Несколько workspace на пользователя:** выбор активного в сессии.
7. **Сумма сбора:** может ли member менять сумму для конкретного event.
8. **RLS:** включить сразу (рекомендуется) или позже.
9. **argon2id vs bcrypt:** argon2id требует Bouncy Castle.
10. **Незарегистрированные members в сборе:** как отмечают «Я перевёл» без сессии.
11. **Audit взносов:** отдельная таблица или поля `confirmed_by/confirmed_at`.
12. **Судьба `users` и бэкапов** при удалении workspace (152-ФЗ retention).

---

### Порядок действий для старта кода
1. M0: smoke-тест `contextLoads()`.
2. Написать миграции `V1__users … V7__notification_logs` (+ `V4__auth_tokens`), с учётом разрыва циклического FK (FK treasurer'а — в конце V3).
3. Зафиксировать спорные пункты §13 (хотя бы 1, 2, 10) — они меняют схему/статусную модель.
4. Выполнить M1 (auth + workspace + изоляция + password reset + rate limiting) — фундамент безопасности.
5. Дальше строго M2 → M6, не перескакивая этапы.