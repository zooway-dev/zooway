package org.zooway.control.db

/** Bind parallel PostgreSQL arrays. The SQL types come from the caller; data is never interpolated. */
internal class ReceiptRows(types: String, rows: List<List<Any?>>) {
    private val columns = types.split(',')
    val bindings = columns.joinToString(",") { "?::${it}[]" }
    val sql get() = "unnest($bindings)"
    val args: Array<Any> = Array(columns.size) { column -> rows.map { it[column]?.toString() }.toTypedArray() }
}
