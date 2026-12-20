package org.zooway.common.i18n

import java.text.MessageFormat
import java.text.ParsePosition
import java.util.Locale
import java.util.ResourceBundle
import org.springframework.context.i18n.LocaleContextHolder

/** UI language never determines a tenant's currency, business timezone or wire representation. */
enum class UiLanguage(val locale: Locale) {
    ZH_CN(Locale.SIMPLIFIED_CHINESE),
    EN(Locale.ENGLISH);

    val tag: String get() = locale.toLanguageTag()
    val listSeparator: String get() = if (this == EN) ", " else "、"

    private val messages by lazy {
        ResourceBundle.getBundle("org.zooway.common.i18n.messages", locale,
            ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES))
    }

    fun text(key: String, vararg values: Any?): String {
        val template = messages.getString(key)
        if (values.isEmpty()) return template
        // Interpolate strings only. MessageFormat would otherwise round numbers and localize dates.
        return MessageFormat(template.replace("'", "''"), locale).format(Array(values.size) { values[it].toString() })
    }

    /** For system-generated history without a message ID in the v1 schema. Only a complete,
     * reversible match to a known template may be displayed in another language. */
    fun recorded(key: String, original: String, firstLabels: List<String> = emptyList()): String {
        val source = if (this == EN) ZH_CN else EN
        val template = source.text(key)
        if ('{' !in template) return if (original == template) text(key) else original
        val position = ParsePosition(0)
        val fields = MessageFormat(template.replace("'", "''"), source.locale).parse(original, position)
            ?: return original
        if (position.index != original.length || source.text(key, *fields) != original) return original
        firstLabels.firstOrNull { source.text(it) == fields[0] }?.let { fields[0] = text(it) }
        return text(key, *fields)
    }

    /** Capture only the language, never a request, in tasks submitted to a shared executor. */
    fun <T> inContext(task: () -> T): T {
        val previous = LocaleContextHolder.getLocaleContext()
        try {
            LocaleContextHolder.setLocale(locale)
            return task()
        } finally {
            LocaleContextHolder.setLocaleContext(previous)
        }
    }

    companion object {
        /** Highest positive quality wins, with the header's order breaking ties. Never use the JVM default. */
        fun from(header: String?): UiLanguage = preferred(header) ?: ZH_CN

        fun preferred(header: String?): UiLanguage? {
            if (header.isNullOrBlank()) return null
            if (header == "zh-CN") return ZH_CN
            if (header == "en") return EN
            var best: UiLanguage? = null
            var weight = 0
            for (item in header.splitToSequence(',')) {
                val range = item.substringBefore(';').trim().substringBefore('-')
                val candidate = when {
                    range.equals("en", true) -> EN
                    range.equals("zh", true) -> ZH_CN
                    else -> continue
                }
                val quality = if (';' in item) quality(item.substringAfter(';').trim()) else 1000
                if (quality > weight) {
                    best = candidate
                    weight = quality
                }
            }
            return best
        }

        private fun quality(parameter: String): Int {
            if (!parameter.substringBefore('=').trim().equals("q", true)) return 0
            val value = parameter.substringAfter('=', "").trim()
            val whole = value.substringBefore('.')
            val fraction = value.substringAfter('.', "")
            if (fraction.length > 3 || fraction.any { it !in '0'..'9' }) return 0
            val millis = fraction.padEnd(3, '0').toInt()
            return when {
                whole == "1" && millis == 0 -> 1000
                whole == "0" -> millis
                else -> 0
            }
        }

        /** For synchronous MVC code. Reactive handlers pass the negotiated value explicitly. */
        fun current(): UiLanguage =
            if (LocaleContextHolder.getLocaleContext()?.locale?.language == "en") EN else ZH_CN
    }
}

fun uiText(key: String, vararg values: Any?): String = UiLanguage.current().text(key, *values)
