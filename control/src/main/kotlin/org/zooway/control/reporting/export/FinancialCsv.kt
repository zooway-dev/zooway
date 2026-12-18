package org.zooway.control.reporting.export

import java.io.Writer
import java.math.BigDecimal
import java.sql.Timestamp

internal fun Writer.csvRow(fields: Iterable<Any?>) {
    fields.forEachIndexed { index, value ->
        if (index != 0) write(",")
        val field = when (value) {
            null -> ""
            is BigDecimal -> value.toPlainString()
            is Number -> value.toString()
            is Timestamp -> value.toInstant().toString()
            else -> value.toString().let { if (it.firstOrNull() in formulaPrefixes) "'" + it else it }
        }
        if (field.any { it == '"' || it == ',' || it == '\r' || it == '\n' }) {
            write("\""); write(field.replace("\"", "\"\"")); write("\"")
        } else write(field)
    }
    write("\r\n")
}

private val formulaPrefixes = setOf('=', '+', '-', '@', '\t', '\r', '\n')
