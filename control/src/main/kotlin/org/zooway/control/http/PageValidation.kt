package org.zooway.control.http

import java.text.MessageFormat
import java.util.ResourceBundle
import org.springframework.web.server.ResponseStatusException
import org.zooway.common.i18n.UiLanguage

/** Only the page envelope is localized. Preserve the original exception for audits and non-page callers. */
internal fun ResponseStatusException.pageReason(language: UiLanguage): String? {
    val source = reason ?: return null
    if (language == UiLanguage.EN) return source
    val category = if (this is ControlProblem)
        body.properties?.get("code") as? String ?: return source
    else statusCode.value().toString()
    return PageValidation.chinese[category to source] ?: source
}

// A sync job persists only a fixed failure category. Localize at read time so the
// scheduler's locale cannot determine what the next operator sees.
internal fun directorySummary(original: String): String {
    if (original.isEmpty() || UiLanguage.current() == UiLanguage.EN) return original
    val oversized = "503.directory.size"
    if (original == PageValidation.en.getString(oversized)) return PageValidation.zh.getString(oversized)
    return PageValidation.chinese["directory" to original] ?: original
}

internal fun ResponseStatusException.importReason(row: Int? = null): String? {
    val detail = pageReason(UiLanguage.current())
    if (row == null) return detail
    // AccountImportRow already includes the row label for field errors.
    if (detail?.startsWith(importMessage("rowPrefix", row)) == true) return detail
    return importMessage("row", row, detail ?: importMessage("account"))
}

internal fun importMessage(key: String, vararg arguments: Any): String =
    validationMessage("import.$key", *arguments)

internal fun validationMessage(key: String, vararg arguments: Any?): String {
    val language = UiLanguage.current()
    val bundle = if (language == UiLanguage.ZH_CN) PageValidation.zh else PageValidation.en
    val template = bundle.getString(key)
    if (arguments.isEmpty()) return template
    return MessageFormat(template.replace("'", "''"), language.locale)
        .format(Array(arguments.size) { arguments[it].toString() })
}

internal fun batchExplanations(reasons: Map<String, String>): Map<String, String> {
    if (reasons.isEmpty() || UiLanguage.current() != UiLanguage.ZH_CN) return reasons
    return reasons.mapValues { (field, reason) ->
        val key = "batch.$field"
        if (PageValidation.en.containsKey(key) && PageValidation.en.getString(key) == reason)
            PageValidation.zh.getString(key) else reason
    }
}

private object PageValidation {
    private fun bundle(language: UiLanguage) = ResourceBundle.getBundle(
        "org.zooway.common.i18n.validation", language.locale,
        ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES))

    // Legacy errors lack message IDs. Require both a matching business code (or status) and exact text.
    // Never replace substrings in upstream messages or diagnostic details.
    val en = bundle(UiLanguage.EN)
    val zh = bundle(UiLanguage.ZH_CN)
    val chinese = en.keySet().filterNot { it.startsWith("import.") || it.startsWith("field.") || it.startsWith("batch.") }
        .associate { key -> (key.substringBefore('.') to en.getString(key)) to zh.getString(key) }
}
