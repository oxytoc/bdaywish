// A11y/тач-дополнение к CSS-dropdown DaisyUI (layouts/base.html: переключатель команд).
// DaisyUI 4 открывает dropdown по :focus-within (label tabindex="0"); на тач-устройствах
// клик вне часто не снимает фокус — меню «залипает» («не всегда работает»). Скрипт:
// закрывает открытый dropdown при клике/тапе вне, при фокусе в другом месте, по Escape;
// поддерживает aria-expanded на label. CSP-safe: внешний файл, без inline.
(function () {
    'use strict';

    function dropdowns() {
        return document.querySelectorAll('.dropdown');
    }

    function closeDropdown(dd) {
        var label = dd.querySelector('label[tabindex]');
        if (label) {
            label.setAttribute('aria-expanded', 'false');
        }
        if (dd.contains(document.activeElement)) {
            document.activeElement.blur();
        }
        if (label === document.activeElement) {
            label.blur();
        }
    }

    function closeAllExcept(current) {
        dropdowns().forEach(function (dd) {
            if (dd !== current) {
                closeDropdown(dd);
            }
        });
    }

    document.addEventListener('click', function (event) {
        var target = event.target;
        var inside = false;
        dropdowns().forEach(function (dd) {
            if (dd.contains(target)) {
                inside = true;
            }
        });
        if (!inside) {
            closeAllExcept(null);
        }
    });

    document.addEventListener('focusin', function (event) {
        var dd = event.target.closest ? event.target.closest('.dropdown') : null;
        closeAllExcept(dd);
        if (dd) {
            var label = dd.querySelector('label[tabindex]');
            if (label) {
                label.setAttribute('aria-expanded', 'true');
            }
        }
    });

    document.addEventListener('keydown', function (event) {
        if (event.key !== 'Escape') {
            return;
        }
        var dd = event.target.closest ? event.target.closest('.dropdown') : null;
        if (!dd) {
            return;
        }
        closeDropdown(dd);
        // Фокус — ЗА пределы dropdown: повторный focus() на label вернул бы фокус внутрь,
        // :focus-within (DaisyUI) снова открыл меню, а focusin-обработчик вернул бы
        // aria-expanded=true. После blur фокус уходит на body — меню закрыто.
        if (document.activeElement && typeof document.activeElement.blur === 'function') {
            document.activeElement.blur();
        }
    });
})();
