// Копирование текста в буфер обмена (invite-код команды) — CSP-safe (без inline).
// Кнопки помечаются атрибутом data-copy-target="<id элемента с текстом>"; делегированный
// listener на document копирует textContent цели и временно меняет надпись кнопки
// («Скопировано» / «Ошибка копирования») — обратная связь без inline-обработчиков.
// Предпочтителен navigator.clipboard (secure context); fallback — временный textarea +
// document.execCommand('copy') для небезопасных контекстов (http без localhost).
document.addEventListener('click', function (event) {
    var button = event.target.closest('[data-copy-target]');
    if (!button) return;
    var target = document.getElementById(button.getAttribute('data-copy-target'));
    if (!target) return;
    var text = (target.textContent || '').trim();
    copyToClipboard(text).then(function () {
        flashButton(button, 'Скопировано');
    }).catch(function () {
        flashButton(button, 'Ошибка копирования');
    });
});

function copyToClipboard(text) {
    if (navigator.clipboard && window.isSecureContext) {
        return navigator.clipboard.writeText(text);
    }
    return new Promise(function (resolve, reject) {
        var textarea = document.createElement('textarea');
        textarea.value = text;
        textarea.setAttribute('readonly', '');
        textarea.style.position = 'absolute';
        textarea.style.left = '-9999px';
        document.body.appendChild(textarea);
        textarea.select();
        var ok = false;
        try {
            ok = document.execCommand('copy');
        } catch (e) {
            ok = false;
        }
        document.body.removeChild(textarea);
        if (ok) resolve(); else reject(new Error('execCommand copy failed'));
    });
}

function flashButton(button, message) {
    var original = button.getAttribute('data-copy-original');
    if (original === null) {
        original = button.textContent;
        button.setAttribute('data-copy-original', original);
    }
    button.textContent = message;
    window.setTimeout(function () {
        button.textContent = original;
    }, 1500);
}
