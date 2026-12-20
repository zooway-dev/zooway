package org.zooway.control.accounts.management

import org.zooway.control.http.badInput
import org.zooway.control.http.importMessage
import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.UUID
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.StringNode

private const val MAX_BYTES = 1_048_576
private const val MAX_ROWS = 200
private const val MAX_COLUMNS = 32

internal fun importIdentifier(value: String?, max: Int, name: String): String =
    value?.takeIf { it.isNotBlank() && it.length <= max && it.none(Char::isISOControl) } ?: badInput(importMessage("invalid", name))

internal class AccountImportRow(val index: Int, private val fields: Map<String, JsonNode>) {
    private fun field(name: String) = fields[name]?.takeUnless { it.isNull }

    fun only(vararg allowed: String) {
        if (fields.keys.any { it !in allowed }) badInput(importMessage("unsupported", index))
    }

    // Passwords and external subjects are case-sensitive. Their owner decides how to validate them.
    fun text(name: String): String? {
        val value = field(name) ?: return null
        return if (value.isString) value.stringValue() else badInput(importMessage("text", index, name))
    }

    fun required(name: String): String = text(name)?.takeUnless(String::isBlank)
        ?: badInput(importMessage("required", index, name))

    fun uuid(name: String): UUID? {
        val raw = text(name) ?: return null
        val id = try { UUID.fromString(raw) } catch (_: IllegalArgumentException) { null }
        if (id == null || !id.toString().equals(raw, ignoreCase = true)) badInput(importMessage("uuid", index, name))
        return id
    }

    fun flag(name: String): Boolean? {
        val value = field(name) ?: return null
        if (value.isBoolean) return value.booleanValue()
        return text(name)?.toBooleanStrictOrNull() ?: badInput(importMessage("boolean", index, name))
    }

    fun names(name: String): Set<String>? {
        val value = field(name) ?: return null
        val items: List<String> = when {
            value.isString -> value.stringValue().split('|')
            value.isArray -> value.values().map {
                if (it.isString) it.stringValue() else badInput(importMessage("names", index, name))
            }
            else -> badInput(importMessage("names", index, name))
        }
        return items.map(String::trim).toSet()
    }
}

@Component
internal class AccountImportInput(mapper: ObjectMapper) {
    private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

    fun read(request: HttpServletRequest): List<AccountImportRow> {
        val bytes = request.inputStream.readNBytes(MAX_BYTES + 1)
        if (bytes.size > MAX_BYTES) badInput("An account import may contain up to 1 MiB")
        val input = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (_: CharacterCodingException) { badInput("Expected UTF-8 input") }
        val rows = when (request.contentType?.substringBefore(';')?.trim()?.lowercase()) {
            "application/json" -> jsonRows(input)
            "text/csv" -> AccountCsv(input).rows()
            else -> badInput("Use application/json or text/csv for an account import")
        }
        if (rows.size !in 1..MAX_ROWS) badInput("Expected 1 to 200 import rows")
        return rows
    }

    private fun jsonRows(input: String): List<AccountImportRow> {
        val root = try { reader.readTree(input) } catch (_: JacksonException) { badInput("Invalid import JSON") }
        val items = if (root.isArray) root else root.get("items")
        if ((!root.isArray && (!root.isObject || root.size() != 1)) || items == null || !items.isArray ||
            items.size() !in 1..MAX_ROWS) badInput("Expected a JSON array of 1 to 200 items")
        return items.mapIndexed { index, item ->
            if (!item.isObject || item.size() !in 1..MAX_COLUMNS) badInput(importMessage("fields", index))
            AccountImportRow(index, item.properties().associate { it.key to it.value })
        }
    }
}

/** Read UTF-8 CSV once, preserving quoted commas, doubled quotes and newlines in field values. */
private class AccountCsv(private val input: String) {
    private var position = 0

    fun rows(): List<AccountImportRow> {
        val headers = record().map(String::trim)
        if (headers.any(String::isBlank) || headers.distinct().size != headers.size) badInput("Invalid CSV header")
        val rows = mutableListOf<AccountImportRow>()
        while (position < input.length) {
            if (rows.size == MAX_ROWS) badInput("Expected up to 200 CSV rows")
            val fields = record()
            if (fields.size != headers.size) badInput(importMessage("columns", rows.size))
            val values = headers.zip(fields).filter { it.second.isNotEmpty() }
                .associate { (key, value) -> key to StringNode.valueOf(value) }
            rows += AccountImportRow(rows.size, values)
        }
        return rows
    }

    private fun record(): List<String> {
        val fields = mutableListOf<String>()
        while (true) {
            if (fields.size == MAX_COLUMNS) badInput("Expected up to 32 CSV columns")
            fields += field()
            if (position == input.length) return fields
            when (input[position++]) {
                ',' -> continue
                '\n' -> return fields
                '\r' -> {
                    if (input.getOrNull(position) == '\n') position++
                    return fields
                }
                else -> badInput("Unexpected text after a quoted CSV field")
            }
        }
    }

    private fun field(): String {
        if (input.getOrNull(position) == '"') return quoted()
        val start = position
        while (position < input.length && input[position] !in ",\r\n") {
            if (input[position++] == '"') badInput("Unexpected quote in CSV field")
        }
        return input.substring(start, position)
    }

    private fun quoted(): String {
        position++
        val value = StringBuilder()
        while (position < input.length) {
            val ch = input[position++]
            if (ch != '"') value.append(ch)
            else if (input.getOrNull(position) != '"') return value.toString()
            else {
                position++
                value.append('"')
            }
        }
        badInput("Unclosed quoted CSV field")
    }
}
