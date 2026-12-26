#!/usr/bin/env python3
"""
Нагрузочный smoke-тест ключевых HTTP-сценариев Birthday App (PLAN.md §5 M6).

НАЗНАЧЕНИЕ: СМОК — короткая проверка отзывчивости ключевых сценариев на живом
приложении (умеренные дефолты: N=100, C=5). Это НЕ полноценное нагрузочное
тестирование (k6/JMeter, длительные прогоны, profiling — вне scope MVP, см.
README «Нагрузочное тестирование») и НЕ ddos.

Только stdlib (urllib + concurrent.futures + statistics) — без внешних зависимостей.

Фазы:
  1. anonymous (включена по умолчанию): GET-микс публичных страниц и статики:
       /login, /js/csrf-htmx.js, /js/confirm-forms.js, /verify-email
     (GET /verify-email без токена рендерит страницу ошибки — HTTP 200, успех).
     Свои эндпоинты: --endpoints "/a,/b" (перекрывает дефолтный микс).
  2. authenticated (--authenticated): ОДИН POST /login (CSRF — скрытое поле
     _csrf формы, fallback meta[name="_csrf"]; сессия из cookie jar), затем
     N × GET /dashboard с session-cookie. POST /login НЕ повторяется — на нём
     rate-limit (app.rate-limit.login-per-minute).
  3. token-страницы (--wish-token / --pay-token или env LOAD_WISH_TOKEN /
     LOAD_PAY_TOKEN): GET /wish/{token} и GET /pay/{token} с отдельным бюджетом
     --token-requests (default 8) — В ПРЕДЕЛАХ rate-limit 10/мин на IP для этих
     путей (GET и POST делят бакет). Без токенов фаза пропускается с пометкой.

Метрики: total/ok/errors по фазе и эндпоинту, rps, min/avg/p95 латентности
(простые персентили, nearest-rank — без numpy).

Выход: 0 — error-rate ≤ --max-error-rate (default 5%);
       1 — error-rate выше порога (quality gate);
       2 — ошибка запуска/настройки (приложение недоступно, логин не прошёл).

Примеры:
  python3 scripts/load-test.py --url http://localhost:8080
  python3 scripts/load-test.py --authenticated --skip-anonymous \
      --email admin@example.com --password 'secret'
  LOAD_WISH_TOKEN=... LOAD_PAY_TOKEN=... python3 scripts/load-test.py
"""

import argparse
import concurrent.futures
import http.cookiejar
import math
import os
import re
import statistics
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

DEFAULT_ANONYMOUS_ENDPOINTS = [
    "/login",
    "/js/csrf-htmx.js",
    "/js/confirm-forms.js",
    "/verify-email",
]

# Успех — 2xx/3xx (редиректы нормальны: POST /login → 302 и т.п.).
OK_STATUS_MAX = 399

BASE_URL = "http://localhost:8080"

_local = threading.local()


# ---------------------------------------------------------------------------
# HTTP-хелперы
# ---------------------------------------------------------------------------

class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """Не следовать за 3xx: редирект вернётся как HTTPError с кодом 302."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _opener(cookie_jar=None, follow_redirects=True):
    handlers = []
    if cookie_jar is not None:
        handlers.append(urllib.request.HTTPCookieProcessor(cookie_jar))
    if not follow_redirects:
        handlers.append(_NoRedirect())
    return urllib.request.build_opener(*handlers)


def _thread_opener():
    """Per-thread opener (anonymous/dashboard-фазы: cookie не нужны —
    сессия authenticated-фазы передаётся явным заголовком Cookie)."""
    opener = getattr(_local, "opener", None)
    if opener is None:
        opener = _opener()
        _local.opener = opener
    return opener


def _request(url, method="GET", data=None, headers=None, timeout=10.0,
             opener=None):
    """Один запрос → (status, latency_ms, error|None). НЕ бросает: сетевые и
    HTTP-ошибки — часть метрик smoke-теста."""
    if opener is None:
        opener = _thread_opener()
    req = urllib.request.Request(url, method=method, data=data, headers=headers or {})
    start = time.monotonic()
    try:
        with opener.open(req, timeout=timeout) as resp:
            resp.read()  # вычитываем тело — иначе latency меряется до получения контента
            return resp.status, (time.monotonic() - start) * 1000.0, None
    except urllib.error.HTTPError as e:
        e.read()
        return e.code, (time.monotonic() - start) * 1000.0, None
    except Exception as e:  # timeout, connection refused, URLError, ...
        return None, (time.monotonic() - start) * 1000.0, f"{type(e).__name__}: {e}"


def _percentile(sorted_values, q):
    """Nearest-rank перцентиль (0 < q ≤ 100): значение на позиции ceil(q/100 * n)."""
    if not sorted_values:
        return None
    idx = max(0, math.ceil(q / 100.0 * len(sorted_values)) - 1)
    return sorted_values[idx]


def _fmt_ms(value):
    return f"{value:.0f}" if value is not None else "—"


# ---------------------------------------------------------------------------
# Прогон GET-фазы (anonymous / token-страницы)
# ---------------------------------------------------------------------------

def run_phase(name, endpoints, requests_total, concurrency, deadline, timeout):
    """N запросов round-robin по эндпоинтам, C воркеров, кап по deadline
    (после дедлайна новые запросы не стартуют)."""
    results = []  # (endpoint, ok, status, latency_ms, error)
    lock = threading.Lock()

    def task(idx):
        if time.monotonic() > deadline:
            return
        endpoint = endpoints[idx % len(endpoints)]
        url = endpoint if endpoint.startswith("http") else BASE_URL.rstrip("/") + endpoint
        status, latency, error = _request(url, timeout=timeout)
        ok = status is not None and status <= OK_STATUS_MAX
        with lock:
            results.append((endpoint, ok, status, latency, error))

    started = time.monotonic()
    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        list(pool.map(task, range(requests_total)))
    elapsed = time.monotonic() - started

    aborted = requests_total - len(results)
    ok_count = sum(1 for r in results if r[1])
    errors = [r for r in results if not r[1]]
    latencies = sorted(r[3] for r in results)

    per_endpoint = {}
    for endpoint in endpoints:
        rows = [r for r in results if r[0] == endpoint]
        if not rows:
            continue
        eps = sorted(r[3] for r in rows)
        per_endpoint[endpoint] = {
            "n": len(rows),
            "ok": sum(1 for r in rows if r[1]),
            "errors": sum(1 for r in rows if not r[1]),
            "min": eps[0],
            "avg": statistics.fmean(eps),
            "p95": _percentile(eps, 95),
        }

    phase = {
        "name": name,
        "total": len(results),
        "aborted": aborted,
        "ok": ok_count,
        "errors": errors,
        "elapsed": elapsed,
        "rps": len(results) / elapsed if elapsed > 0 else 0.0,
        "min": latencies[0] if latencies else None,
        "avg": statistics.fmean(latencies) if latencies else None,
        "p95": _percentile(latencies, 95),
        "per_endpoint": per_endpoint,
    }
    print_phase(phase)
    return phase


def print_phase(phase):
    print(f"--- Фаза: {phase['name']} ---")
    for endpoint, row in phase["per_endpoint"].items():
        print(f"  {endpoint:<34} n={row['n']:<4} ok={row['ok']:<4} err={row['errors']:<3} "
              f"min/avg/p95 = {_fmt_ms(row['min'])}/{_fmt_ms(row['avg'])}/"
              f"{_fmt_ms(row['p95'])} мс")
    err_rate = len(phase["errors"]) / phase["total"] * 100 if phase["total"] else 0.0
    print(f"  Итого фазы: total={phase['total']} ok={phase['ok']} "
          f"errors={len(phase['errors'])} ({err_rate:.1f}%) | "
          f"elapsed={phase['elapsed']:.1f}s | rps={phase['rps']:.1f} | "
          f"min/avg/p95 = {_fmt_ms(phase['min'])}/{_fmt_ms(phase['avg'])}/"
          f"{_fmt_ms(phase['p95'])} мс"
          + (f" | aborted(deadline)={phase['aborted']}" if phase["aborted"] else ""))
    if phase["errors"]:
        by_status = {}
        samples = []
        for _, _, status, _, error in phase["errors"]:
            key = status if status is not None else "network"
            by_status[key] = by_status.get(key, 0) + 1
            if len(samples) < 3 and error:
                samples.append(error)
        print(f"  Ошибки по статусам: {by_status}")
        for s in samples:
            print(f"    пример: {s}")
    print()


# ---------------------------------------------------------------------------
# Authenticated-фаза: один POST /login с CSRF → N × GET /dashboard
# ---------------------------------------------------------------------------

def _fetch_login_page(jar, timeout):
    """GET /login с cookie jar → (html|None, описание ошибки|None)."""
    url = BASE_URL.rstrip("/") + "/login"
    req = urllib.request.Request(url)
    try:
        with _opener(cookie_jar=jar).open(req, timeout=timeout) as resp:
            return resp.read().decode("utf-8", errors="replace"), None
    except urllib.error.HTTPError as e:
        return None, f"GET /login → HTTP {e.code}"
    except Exception as e:
        return None, f"GET /login — {type(e).__name__}: {e}"


def _extract_csrf(html):
    """CSRF-токен со страницы логина: скрытое поле _csrf формы ( Thymeleaf/Spring
    Security рендерит его через th:action), fallback — meta[name="_csrf"].
    Значение МАСКИРОВАННОЕ (XorCsrfTokenRequestAttributeHandler) — его и отправляем."""
    patterns = (
        r'<input[^>]*\bname="_csrf"[^>]*\bvalue="([^"]+)"',
        r'<input[^>]*\bvalue="([^"]+)"[^>]*\bname="_csrf"',
        r'<meta[^>]*\bname="_csrf"[^>]*\bcontent="([^"]+)"',
        r'<meta[^>]*\bcontent="([^"]+)"[^>]*\bname="_csrf"',
    )
    for pattern in patterns:
        m = re.search(pattern, html)
        if m:
            return m.group(1)
    return None


def authenticated_login(email, password, timeout):
    """ОДИН POST /login с CSRF. Возвращает (cookie_header|None, исход|str).

    Успех — 302 с Location НЕ на /login (не /login?error). Сессию берём из
    cookie jar: после логина fixation protection меняет id сессии, новый
    SESSION приходит в Set-Cookie ответа 302."""
    jar = http.cookiejar.CookieJar()
    html, err = _fetch_login_page(jar, timeout)
    if err:
        return None, err

    csrf = _extract_csrf(html)
    if not csrf:
        return None, "не найден CSRF-токен (_csrf) на странице /login"

    url = BASE_URL.rstrip("/") + "/login"
    body = urllib.parse.urlencode(
        {"username": email, "password": password, "_csrf": csrf}
    ).encode("utf-8")
    status, latency, err = _request(
        url, method="POST", data=body,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        timeout=timeout, opener=_opener(cookie_jar=jar, follow_redirects=False),
    )
    if err:
        return None, f"POST /login — сетевая ошибка: {err}"
    if status not in (301, 302, 303, 307, 308):
        return None, f"POST /login — ожидался редирект, получен status={status}"

    cookie_header = "; ".join(f"{c.name}={c.value}" for c in jar)
    if not cookie_header:
        return None, "после POST /login cookie jar пуст — сессия не установлена"
    return cookie_header, f"POST /login → {status} за {latency:.0f} мс (сессия установлена)"


def run_authenticated_phase(requests_total, concurrency, deadline, timeout,
                            email, password):
    """ОДИН POST /login → N × GET /dashboard с session-cookie."""
    print("--- Фаза: authenticated (POST /login ×1 → GET /dashboard ×N) ---")
    cookie_header, outcome = authenticated_login(email, password, timeout)
    print(f"  login: {outcome}")
    if cookie_header is None:
        print("  АВТОРИЗАЦИЯ НЕ ПРОШЛА — фаза пропущена (exit 2).", file=sys.stderr)
        sys.exit(2)

    dashboard = BASE_URL.rstrip("/") + "/dashboard"
    results = []  # (ok, status, latency_ms, error)
    lock = threading.Lock()

    def task(_):
        if time.monotonic() > deadline:
            return
        req = urllib.request.Request(dashboard, headers={"Cookie": cookie_header})
        start = time.monotonic()
        try:
            with _thread_opener().open(req, timeout=timeout) as resp:
                resp.read()
                status, final_url = resp.status, resp.geturl()
        except urllib.error.HTTPError as e:
            e.read()
            status = e.code
            final_url = e.geturl() if hasattr(e, "geturl") else dashboard
        except Exception as e:
            with lock:
                results.append((False, None, (time.monotonic() - start) * 1000.0,
                                f"{type(e).__name__}: {e}"))
            return
        latency = (time.monotonic() - start) * 1000.0
        # Потеря сессии → 302 на /login (после редиректа финальный URL содержит /login).
        ok = status <= OK_STATUS_MAX and "/login" not in final_url
        with lock:
            results.append((ok, status, latency,
                            None if ok else f"status={status}, final={final_url}"))

    started = time.monotonic()
    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        list(pool.map(task, range(requests_total)))
    elapsed = time.monotonic() - started

    ok_count = sum(1 for r in results if r[0])
    errors = [r for r in results if not r[0]]
    latencies = sorted(r[2] for r in results)
    total = len(results)
    print(f"  GET /dashboard                    n={total:<4} ok={ok_count:<4} "
          f"err={len(errors):<3} min/avg/p95 = {_fmt_ms(latencies[0] if latencies else None)}/"
          f"{_fmt_ms(statistics.fmean(latencies) if latencies else None)}/"
          f"{_fmt_ms(_percentile(latencies, 95))} мс")
    print(f"  Итого фазы: total={total} ok={ok_count} errors={len(errors)} | "
          f"elapsed={elapsed:.1f}s | rps={total / elapsed if elapsed > 0 else 0.0:.1f}")
    for ok, status, _, error in errors[:3]:
        print(f"    пример ошибки: status={status} {error or ''}")
    print()
    return {"total": total, "ok": ok_count, "errors": len(errors)}


# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------

def parse_args(argv=None):
    p = argparse.ArgumentParser(
        description="Нагрузочный smoke-тест ключевых HTTP-сценариев Birthday App "
                    "(PLAN.md §5 M6). Только stdlib; дефолты умеренные (N=100, C=5).",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    p.add_argument("--url", default=os.environ.get("LOAD_URL", "http://localhost:8080"),
                   help="базовый URL приложения")
    p.add_argument("--requests", "-n", type=int, default=100,
                   help="число запросов на фазу (anonymous / dashboard)")
    p.add_argument("--concurrency", "-c", type=int, default=5,
                   help="число параллельных воркеров")
    p.add_argument("--duration", type=int, default=120,
                   help="кап длительности прогона, секунды (после — новые запросы "
                        "не стартуют)")
    p.add_argument("--endpoints", default=None,
                   help="через запятую — свой список GET-эндпоинтов (перекрывает "
                        "дефолтный микс anonymous-фазы)")
    p.add_argument("--authenticated", action="store_true",
                   help="authenticated-фаза: POST /login ×1 → GET /dashboard ×N")
    p.add_argument("--skip-anonymous", action="store_true",
                   help="пропустить anonymous-фазу (имеет смысл с --authenticated)")
    p.add_argument("--email", default=os.environ.get("LOAD_LOGIN_EMAIL"),
                   help="email для --authenticated (или env LOAD_LOGIN_EMAIL)")
    p.add_argument("--password", default=os.environ.get("LOAD_LOGIN_PASSWORD"),
                   help="пароль для --authenticated (или env LOAD_LOGIN_PASSWORD)")
    p.add_argument("--wish-token", default=os.environ.get("LOAD_WISH_TOKEN"),
                   help="magic_token для /wish/{token} (или env LOAD_WISH_TOKEN)")
    p.add_argument("--pay-token", default=os.environ.get("LOAD_PAY_TOKEN"),
                   help="payment_token для /pay/{token} (или env LOAD_PAY_TOKEN)")
    p.add_argument("--token-requests", type=int, default=8,
                   help="бюджет запросов НА токен-эндпоинт (default 8 — в пределах "
                        "rate-limit 10/мин на IP для /wish и /pay)")
    p.add_argument("--max-error-rate", type=float, default=0.05,
                   help="порог error-rate (доля 0..1); выше — exit 1")
    p.add_argument("--timeout", type=float, default=10.0,
                   help="timeout одного запроса, секунды")
    return p.parse_args(argv)


def health_check(base_url, timeout):
    """Приложение должно быть доступно (любой HTTP-ответ). Иначе — exit 2."""
    url = base_url.rstrip("/") + "/actuator/health"
    status, _, error = _request(url, timeout=timeout)
    if error:
        print(f"ОШИБКА: приложение недоступно по {base_url} ({error}). "
              f"Запустите его (make run-dev / ./gradlew bootRun) и повторите.",
              file=sys.stderr)
        sys.exit(2)
    print(f"health: GET {url} → {status}")
    print()


def main(argv=None):
    global BASE_URL
    args = parse_args(argv)
    # Валидация входа (ревью M6b3a, MINOR-2): concurrency/requests < 1 роняют
    # ThreadPoolExecutor неуправляемым ValueError — валидируем заранее (exit 2,
    # в стиле скрипта: sys.exit внутри функций, return main() не используется).
    if args.concurrency < 1:
        print("Ошибка: --concurrency должен быть >= 1", file=sys.stderr)
        sys.exit(2)
    if args.requests < 1:
        print("Ошибка: --requests должен быть >= 1", file=sys.stderr)
        sys.exit(2)
    BASE_URL = args.url

    print("=== Birthday App — нагрузочный smoke (PLAN §5 M6) ===")
    print(f"URL={BASE_URL} | requests={args.requests} | concurrency={args.concurrency} | "
          f"duration-cap={args.duration}s | max-error-rate={args.max_error_rate:.0%}")
    print()
    health_check(BASE_URL, args.timeout)

    deadline = time.monotonic() + args.duration
    phases = []  # (ok, errors) — для сводного error-rate

    # Фаза 1: anonymous.
    if not args.skip_anonymous:
        endpoints = ([e.strip() for e in args.endpoints.split(",") if e.strip()]
                     if args.endpoints else DEFAULT_ANONYMOUS_ENDPOINTS)
        phase = run_phase(f"anonymous ({len(endpoints)} эндпоинтов)", endpoints,
                          args.requests, args.concurrency, deadline, args.timeout)
        phases.append((phase["ok"], len(phase["errors"])))

    # Фаза 2: authenticated.
    if args.authenticated:
        if not args.email or not args.password:
            print("ОШИБКА: --authenticated требует --email/--password "
                  "(или env LOAD_LOGIN_EMAIL/LOAD_LOGIN_PASSWORD).", file=sys.stderr)
            sys.exit(2)
        r = run_authenticated_phase(args.requests, args.concurrency, deadline,
                                    timeout=args.timeout, email=args.email,
                                    password=args.password)
        phases.append((r["ok"], r["errors"]))

    # Фаза 3: токен-страницы (опционально).
    tokens = []
    if args.wish_token:
        tokens.append(("wish", args.wish_token))
    if args.pay_token:
        tokens.append(("pay", args.pay_token))
    if tokens:
        paths = [f"/{kind}/{token}" for kind, token in tokens]
        phase = run_phase(f"token-страницы ({', '.join(paths)})", paths,
                          args.token_requests * len(paths), args.concurrency,
                          deadline, args.timeout)
        phases.append((phase["ok"], len(phase["errors"])))
    else:
        print("--- Фаза: token-страницы — ПРОПУЩЕНА "
              "(не заданы --wish-token/--pay-token или LOAD_WISH_TOKEN/LOAD_PAY_TOKEN) ---")
        print()

    # Сводка и quality gate.
    total_ok = sum(ok for ok, _ in phases)
    total_err = sum(err for _, err in phases)
    total = total_ok + total_err
    rate = total_err / total if total else 0.0
    passed = rate <= args.max_error_rate
    print(f"ИТОГ: total={total} ok={total_ok} errors={total_err} "
          f"error-rate={rate:.1%} (порог {args.max_error_rate:.0%}) → "
          f"{'PASS' if passed else 'FAIL'}")
    sys.exit(0 if passed else 1)


if __name__ == "__main__":
    main()
