// Маска телефона СБП «+7 (___) ___-__-__» — CSP-safe (без inline).
// Поля помечаются атрибутом data-phone-mask (настройки команды + override события).
// Делегированный listener на document: при вводе значение перерижается — только цифры;
// ведущая 8 или 7 при 11 цифрах отбрасывается (код страны), максимум 10 цифр после +7.
// Пустой ввод → пустая строка (поле опционально). Позицию каретки не сохраняем —
// осознанное упрощение маски для form-input'ов такой длины.
document.addEventListener('input', function (event) {
    var input = event.target;
    if (!input || !input.matches || !input.matches('[data-phone-mask]')) return;
    var formatted = formatPhone(input.value);
    if (input.value !== formatted) input.value = formatted;
});

function formatPhone(value) {
    var digits = value.replace(/\D/g, '');
    if (digits.length === 11 && (digits.charAt(0) === '8' || digits.charAt(0) === '7')) {
        digits = digits.slice(1); // отбрасываем код страны 8/7 — маска сама добавит +7
    }
    digits = digits.slice(0, 10);
    if (!digits) return '';
    var out = '+7';
    out += ' (' + digits.slice(0, Math.min(3, digits.length));
    if (digits.length >= 3) out += ')';
    if (digits.length > 3) out += ' ' + digits.slice(3, 6);
    if (digits.length > 6) out += '-' + digits.slice(6, 8);
    if (digits.length > 8) out += '-' + digits.slice(8, 10);
    return out;
}
