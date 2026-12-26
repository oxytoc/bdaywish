// Подтверждение опасных действий (удаление команды / аккаунта / коллеги) — M6b1.
// Раньше — inline onsubmit="return confirm(...)" в формах dashboard/profile/members-list;
// CSP script-src без 'unsafe-inline' блокирует inline-обработчики (атрибуты governed
// script-src-attr → fallback script-src), поэтому логика вынесена сюда: формы помечаются
// атрибутом data-confirm="<тек>", делегированный listener на document отменяет submit,
// если confirm отклонён — поведение эквивалентно onsubmit="return confirm(...)".
document.addEventListener('submit', function (event) {
    var form = event.target;
    if (!form || form.tagName !== 'FORM') return;
    var message = form.getAttribute('data-confirm');
    if (message && !window.confirm(message)) {
        event.preventDefault();
    }
});
