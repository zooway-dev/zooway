package org.zooway.control.db

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import java.time.Instant

/** Integer timestamp columns represent exact milliseconds. Apply both half-open bounds with ceiling. */
internal fun Instant.millisCeiling(): Long = toEpochMilli() + if (nano % 1_000_000 == 0) 0L else 1L

internal fun billingPageOffset(page: Int,size: Int): Int {
    if (page<1 || size !in 1..200 || (page-1L)*size>Int.MAX_VALUE) badInput("Invalid page or size")
    return (page-1)*size
}

internal const val UNPAGED_ACCOUNT_LIMIT = 1_000

internal fun <T> List<T>.checkedAccountList(): List<T> {
    if (size > UNPAGED_ACCOUNT_LIMIT) badInput(uiText("page.unpaged", UNPAGED_ACCOUNT_LIMIT))
    return this
}

internal data class ControlListPage(val page: Int, val size: Int) {
    init { if (page < 1 || size !in 1..200) badInput("Expected page >= 1 and size between 1 and 200") }
    val offset: Long get() = (page - 1L) * size
    fun result(items: List<*>, total: Long): Map<String, Any> =
        mapOf("page" to page, "size" to size, "items" to items, "total" to total)
}

/** Only JDBC column labels are transformed. Raw supplier payloads, price keys and other values remain intact. */
internal fun controlRow(row: Map<String, Any?>): Map<String, Any?> = row.mapKeys { (key, _) ->
    if ('_' !in key) key else buildString(key.length) {
        var upper = false
        for (ch in key) {
            if (ch == '_') upper = true else {
                append(if (upper) ch.uppercaseChar() else ch)
                upper = false
            }
        }
    }
}
