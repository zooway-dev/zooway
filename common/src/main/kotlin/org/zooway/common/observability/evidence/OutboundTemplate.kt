package org.zooway.common.observability.evidence

import java.util.IdentityHashMap
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.NullNode
import tools.jackson.databind.node.ObjectNode

private const val MIN_REFERENCE_BYTES = 64

/** A container key contains only field names and child IDs. Deep schemas and long prompts are scanned once per tree. */
private class SourceValues {
    private class Value(val id: Int, val size: Int, var from: List<Any>? = null)
    private val values = HashMap<Any, Value>()
    private val matches = IdentityHashMap<JsonNode, List<Any>>()

    fun match(source: ObjectNode, outbound: ObjectNode) {
        visit(source, ArrayList(), true)
        visit(outbound, ArrayList(), false)
    }

    // The exact wire check is separate. Size here only decides whether saving a path is worthwhile.
    private fun textSize(text: String) = if (text.length >= MIN_REFERENCE_BYTES) MIN_REFERENCE_BYTES else text.toByteArray().size

    private fun visit(node: JsonNode, path: MutableList<Any>, source: Boolean): Value? {
        var size: Int
        val key: Any
        if (node.isContainer) {
            val children = ArrayList<Any>(node.size() + 1)
            children.add(node.nodeType)
            size = 2
            fun child(step: Any, value: JsonNode) {
                path.add(step)
                val entry = visit(value, path, source)
                path.removeAt(path.lastIndex)
                children.add(entry?.id ?: -1) // An unknown outbound child prevents a match on its parent.
                size = minOf(MIN_REFERENCE_BYTES, size + (entry?.size ?: 0) + 1)
            }
            if (node is ObjectNode) {
                for ((name, value) in node.properties()) {
                    children.add(name)
                    size = minOf(MIN_REFERENCE_BYTES, size + textSize(name) + 3)
                    child(name, value)
                }
            } else {
                node.forEachIndexed { index, value -> child(index, value) }
            }
            key = children
        } else {
            // Decimal equality in Jackson ignores scale. Its JSON token retains the exact representation.
            key = if (node.isNumber) node.toString() else node
            size = textSize(if (node.isString) node.stringValue() else key.toString())
        }
        if (!source) return values[key]?.also { entry -> entry.from?.let { matches[node] = it } }
        val entry = values.getOrPut(key) { Value(values.size, size) }
        if (entry.from == null && size >= MIN_REFERENCE_BYTES && (node.isContainer || node.isString)) entry.from = path.toList()
        return entry
    }

    fun template(node: JsonNode, path: MutableList<Any>, refs: ArrayNode): JsonNode {
        matches[node]?.let { from ->
            val ref = refs.addObject()
            writePath(ref.putArray("to"), path)
            writePath(ref.putArray("from"), from)
            return NullNode.getInstance()
        }
        fun child(step: Any, value: JsonNode): JsonNode {
            path.add(step)
            val literal = template(value, path, refs)
            path.removeAt(path.lastIndex)
            return literal
        }
        return when (node) {
            is ObjectNode -> node.objectNode().also { result ->
                for ((name, value) in node.properties()) result.set(name, child(name, value))
            }
            is ArrayNode -> node.arrayNode().also { result -> node.forEachIndexed { i, value -> result.add(child(i, value)) } }
            else -> node
        }
    }

    private fun writePath(array: ArrayNode, path: List<Any>) {
        for (step in path) if (step is String) array.add(step) else array.add(step as Int)
    }
}

internal fun recordOutboundTemplate(changes: ObjectNode, original: ObjectNode, outbound: ObjectNode): Boolean {
    val values = SourceValues()
    values.match(original, outbound)
    val refs = changes.putArray("refs")
    changes.set("template", values.template(outbound, ArrayList(), refs))
    return !refs.isEmpty
}

private fun pathValue(root: JsonNode, path: ArrayNode, length: Int = path.size()): JsonNode? {
    var node = root
    for (i in 0 until length) {
        val step = path[i]
        node = when {
            node is ObjectNode && step.isString -> node.get(step.stringValue())
            node is ArrayNode && step.isIntegralNumber && step.canConvertToInt() -> node.get(step.intValue())
            else -> null
        } ?: return null
    }
    return node
}

internal fun restoreOutboundTemplate(changes: ObjectNode, original: ObjectNode): ObjectNode? {
    val template = changes.get("template") ?: return null
    val refs = changes.get("refs") as? ArrayNode ?: return null
    val result = template.deepCopy()
    for (ref in refs) {
        val to = ref.get("to") as? ArrayNode ?: return null
        val from = ref.get("from") as? ArrayNode ?: return null
        val value = pathValue(original, from)?.takeUnless { it.isNull } ?: return null
        // Only original holes can be filled. Overlapping paths must never edit a referenced input object.
        if (pathValue(template, to)?.isNull != true || pathValue(result, to)?.isNull != true) return null
        if (to.isEmpty) return (value as? ObjectNode)?.takeIf { refs.size() == 1 }
        val step = to.last()
        val parent = pathValue(result, to, to.size() - 1)
        when {
            parent is ObjectNode && step.isString -> parent.set(step.stringValue(), value)
            parent is ArrayNode && step.isIntegralNumber && step.canConvertToInt() -> parent.set(step.intValue(), value)
            else -> return null
        }
    }
    return result as? ObjectNode
}
