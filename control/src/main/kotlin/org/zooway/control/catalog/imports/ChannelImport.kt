package org.zooway.control.catalog.imports

import org.zooway.control.catalog.ImportResult
import org.zooway.control.http.badInput
import tools.jackson.databind.JsonNode

internal data class ChannelImportRequest(val items: List<JsonNode>, val dryRun: Boolean = true, val expectedRevision: Long? = null) {
    override fun toString() = "ChannelImportRequest(items=${items.size}, dryRun=$dryRun)"

    fun rows(): List<ImportResult> {
        if (items.size !in 1..200) badInput("Expected 1 to 200 import items")
        return items.mapIndexed { index, item -> ImportResult(index, importText(item, "kind"), importText(item, "id")?.trim(), false) }
    }
}

internal fun importText(node: JsonNode, field: String): String? = node.get(field)?.takeIf { it.isString }?.stringValue()
