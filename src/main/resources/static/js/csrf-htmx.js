// CSRF для HTMX: заголовок X-XSRF-TOKEN = МАСКИРОВАННОЕ значение из meta[name="_csrf"]
// (правило 3 AGENTS.md). В Spring Security 6.x cookie XSRF-TOKEN хранит RAW-токен,
// но сервер требует XOR-маскированное значение (дефолт XorCsrfTokenRequestAttributeHandler,
// BREACH-защита) — raw из cookie в заголовке даёт 403, поэтому читаем meta, а не cookie.
// Обычные формы <form th:action> закрываются скрытым _csrf от Spring Security.
//
// M6b1: вынесено из inline-<script> фрагмента layout/base :: scripts — CSP script-src
// без 'unsafe-inline' блокирует inline-скрипты. Подключается в конце body БЕЗ defer
// (порядок после htmx сохранён), поэтому document.body уже существует.
document.body.addEventListener('htmx:configRequest', function (event) {
    var meta = document.querySelector('meta[name="_csrf"]');
    if (meta && meta.content) event.detail.headers['X-XSRF-TOKEN'] = meta.content;
});
