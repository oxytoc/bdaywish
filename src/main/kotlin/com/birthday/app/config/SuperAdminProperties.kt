package com.birthday.app.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Свойства супер-администратора проекта (`app.superadmin.*`).
 *
 * [email] — email первой учётной записи, которой при старте приложения проставляется флаг
 * `users.is_superadmin` ([SuperAdminBootstrap]). Заполняется через окружение
 * (env `APP_SUPERADMIN_EMAIL`, application.yml); пусто (дефолт) — startup-компонент ничего
 * не меняет (супер-админ выдаётся вручную в БД или через этот env).
 */
@Component
@ConfigurationProperties(prefix = "app.superadmin")
class SuperAdminProperties {

    /** Email учётки для флага супер-админа; пусто — startup не трогает `users.is_superadmin`. */
    var email: String = ""
}
