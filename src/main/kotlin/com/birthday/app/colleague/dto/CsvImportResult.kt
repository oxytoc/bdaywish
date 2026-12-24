package com.birthday.app.colleague.dto

/**
 * Результат CSV-импорта коллег (PLAN.md §5 M2).
 *
 * **Частичный импорт** (решение зафиксировано в отчёте M2): валидные строки импортируются,
 * невалидные — пропускаются с указанием номера строки и причины. [importedCount] — число
 * созданных member'ов; [errors] — по одной записи на невалидную строку ([rowNum] — 1-based
 * номер строки файла, заголовок — строка 1).
 */
data class CsvImportResult(
    val importedCount: Int,
    val errors: List<RowError> = emptyList(),
) {
    /** Ошибка одной строки файла: [rowNum] (1-based) + человекочитаемое [message]. */
    data class RowError(val rowNum: Int, val message: String)
}
