package com.birthday.app.colleague.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Свойства коллег (`app.members.*`, PLAN.md §5 M2) — лимиты CSV-импорта.
 *
 * - [csvMaxRows] — максимум строк данных (без заголовка) в одном файле; превышение → отказ
 *   всего импорта (не processed частично, чтобы не грузить БД бесконечными файлами).
 * - [csvMaxBytes] — максимум размера файла (байты); проверяется в контроллере до парсинга.
 *
 * Дефолты дублируются в application.yml (`app.members.csv-max-rows`, `app.members.csv-max-bytes`).
 */
@Component
@ConfigurationProperties(prefix = "app.members")
class MemberProperties {

    /** Максимум строк данных в CSV (заголовок не считается). */
    var csvMaxRows: Int = 500

    /** Максимальный размер CSV-файла в байтах (дефолт 1 МБ). */
    var csvMaxBytes: Long = 1_048_576
}
