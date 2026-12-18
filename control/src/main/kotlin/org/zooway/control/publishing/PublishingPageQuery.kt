package org.zooway.control.publishing

import org.zooway.control.catalog.catalogRow
import org.zooway.control.http.badInput
import org.springframework.jdbc.core.JdbcTemplate

internal data class PublishingPage(val items: List<Map<String, Any?>>, val total: Long, val page: Int, val size: Int)

internal fun JdbcTemplate.publishingPage(page: Int, size: Int, columns: String, from: String,
                                        order: String, vararg args: Any): PublishingPage {
    if (page < 1 || size !in 1..200) badInput("Expected page >= 1 and size between 1 and 200")
    val total = queryForObject("SELECT count(*) $from", Long::class.java, *args)!!
    val offset = (page - 1L) * size
    val items = if (offset >= total) emptyList() else query("SELECT $columns $from ORDER BY $order LIMIT ? OFFSET ?",
        { row, _ -> catalogRow(row) }, *args, size, offset)
    return PublishingPage(items, total, page, size)
}

internal fun bodyText(value: String, limit: Int): String = value.trim().takeIf { text ->
    text.length in 1..limit && text.none { it.isISOControl() && it !in "\n\r\t" }
} ?: badInput("Invalid message text")
