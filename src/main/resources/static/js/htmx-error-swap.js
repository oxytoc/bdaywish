// HTMX 2.x по умолчанию НЕ свопит ответы 4xx/5xx: фрагменты ошибок сервера
// (public/error/fragment — 403 / 429 / «сессия истекла») до DOM не доезжали,
// пользователь не видел ошибку. На htmx:beforeSwap для ответов с ошибкой и
// content-type text/html разрешаем своп (shouldSwap = true) — фрагмент
// заменяет содержимое целевого элемента.
// CSP-safe: внешний файл (script-src 'self'); подключается в layouts/base :: scripts
// в конце body БЕЗ defer — тот же паттерн, что у csrf-htmx.js.
document.body.addEventListener('htmx:beforeSwap', function (event) {
    var detail = event.detail;
    if (!detail || !detail.isError) return;
    var xhr = detail.xhr;
    if (!xhr) return;
    var contentType = xhr.getResponseHeader('Content-Type');
    if (contentType && contentType.indexOf('text/html') !== -1) {
        detail.shouldSwap = true;
    }
});
