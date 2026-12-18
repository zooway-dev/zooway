package org.zooway.common.observability.evidence

import java.security.MessageDigest
import java.util.HexFormat
import tools.jackson.core.exc.StreamConstraintsException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.exc.JsonNodeException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/** Evidence for the exact HTTP body. Readers only need the incoming JSON and this record. */
object OutboundRequestDelta {
    private val evidenceReader = JsonMapper.shared().readerFor(ObjectNode::class.java)
        .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    fun encode(mapper: ObjectMapper, sourceAttempt: String, model: String, original: ObjectNode,
               outbound: ObjectNode, wire: ByteArray, convertedProtocols: Pair<String, String>? = null): ByteArray? {
        val changes = mapper.createObjectNode().put("sourceAttemptId", sourceAttempt).put("outboundModel", model)
            .put("bytes", wire.size).put("sha256", digest(wire))
        if (convertedProtocols == null) {
            recordFields(changes, original, outbound)
        } else {
            changes.put("inboundProtocol", convertedProtocols.first).put("outboundProtocol", convertedProtocols.second)
            if (!recordOutboundTemplate(changes, original, outbound)) return null
        }
        return try {
            val encoded = mapper.writeValueAsBytes(changes)
            if (encoded.size >= wire.size || encoded.size > InferenceBodyGzip.PIECE_BYTES) return null
            // Verify the persisted representation with the same decimal semantics as the detail reader.
            val rebuilt = restore(mapper, evidenceReader.readValue<ObjectNode>(encoded), original) ?: return null
            encoded.takeIf { rebuilt.contentEquals(wire) }
        } catch (_: StreamConstraintsException) {
            // A valid provider body at the nesting limit gains a level in the evidence envelope.
            null
        }
    }

    private fun recordFields(changes: ObjectNode, original: ObjectNode, outbound: ObjectNode) {
        val fields = changes.putArray("fields")
        val set = changes.putObject("set")
        val removed = changes.putArray("removed")
        for (name in original.propertyNames()) if (!outbound.has(name)) removed.add(name)
        for ((name, value) in outbound.properties()) {
            fields.add(name)
            val previous = original.get(name)
            if (previous == value) continue
            if (previous is ArrayNode && value is ArrayNode && previous.size() > 0 &&
                saveArrayEdit(changes, name, previous, value)) continue
            set.set(name, value)
        }
    }

    /** System instructions can replace the first message or add one; preserve the untouched conversation tail. */
    private fun saveArrayEdit(changes: ObjectNode, name: String, old: ArrayNode, updated: ArrayNode): Boolean {
        val shortest = minOf(old.size(), updated.size())
        var start = 0
        while (start < shortest && old[start] == updated[start]) start++
        var tail = 0
        while (tail < shortest - start && old[old.size()-tail-1] == updated[updated.size()-tail-1]) tail++
        if (start + tail == 0) return false
        val edit = changes.withObjectProperty("arrays").putObject(name).put("at", start).put("remove", old.size()-start-tail)
        val items = edit.putArray("items")
        for (i in start until updated.size()-tail) items.add(updated[i])
        return true
    }

    /** Null means that the stored input or change record cannot prove what the provider received. */
    fun restore(mapper: ObjectMapper, changes: ObjectNode, original: ObjectNode): ByteArray? {
        val output = (if (changes.has("template") || changes.has("refs")) restoreOutboundTemplate(changes, original)
                      else replay(mapper, changes, original)) ?: return null
        val bytes = try { mapper.writeValueAsBytes(output) } catch (_: StreamConstraintsException) { return null }
        return bytes.takeIf { it.size == changes.path("bytes").asInt(-1) && digest(it) == changes.path("sha256").asString("") }
    }

    private fun replay(mapper: ObjectMapper, changes: ObjectNode, original: ObjectNode): ObjectNode? {
        val fields = changes.get("fields") as? ArrayNode ?: return null
        val set = changes.get("set") as? ObjectNode ?: return null
        val output = mapper.createObjectNode()
        for (field in fields) {
            if (field.isNull) return null
            if (!field.isString) throw JsonNodeException.from(field, "Expected a string field name in the outbound delta")
            val name = field.stringValue() ?: return null
            val edit = changes.path("arrays").get(name)
            val value = when {
                edit is ObjectNode -> editArray(original.get(name) as? ArrayNode ?: return null, edit)
                set.has(name) -> set.get(name)
                else -> original.get(name)
            } ?: return null
            output.set(name, value)
        }
        return output
    }

    private fun editArray(source: ArrayNode, edit: ObjectNode): ArrayNode? {
        val at = edit.path("at").asInt(-1)
        val count = edit.path("remove").asInt(-1)
        val items = edit.get("items") as? ArrayNode ?: return null
        if (at !in 0..source.size() || count !in 0..source.size()-at) return null
        val result = source.arrayNode()
        for (i in 0 until at) result.add(source[i])
        result.addAll(items)
        for (i in at+count until source.size()) result.add(source[i])
        return result
    }

    private fun digest(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
