package com.birthday.app.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Контакты разработчика для нижнего футера (`app.developer.*`, M10.6).
 *
 * Пустые значения (дефолт) — строка «Разработчик: ...» в футере СКРЫВАЕТСЯ: данных
 * оператора пока нет, вымышленные контакты подставлять нельзя; правовые плейсхолдеры
 * `[УКАЗАТЬ: ...]` живут на страницах /terms и /privacy (черновики до юр.экспертизы).
 * Заполняется через окружение: APP_DEVELOPER_NAME / APP_DEVELOPER_EMAIL (application.yml).
 */
@Component
@ConfigurationProperties(prefix = "app.developer")
class DeveloperProperties {

    /** Имя разработчика; пусто — строка футера скрыта (вместе с email). */
    var name: String = ""

    /** Email разработчика; отображается только вместе с заполненным [name]. */
    var email: String = ""
}
