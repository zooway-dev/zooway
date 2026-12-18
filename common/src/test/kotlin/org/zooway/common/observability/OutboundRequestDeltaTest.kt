package org.zooway.common.observability

import org.zooway.common.observability.evidence.OutboundRequestDelta
import org.zooway.common.observability.reporting.capture.InferenceLog
import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.core.StreamWriteConstraints
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

internal class OutboundRequestDeltaTest {
    private val mapper = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
    private val conversion = "chat" to "messages"
    private val prompt = "中🙂原文".repeat(2048)

    private fun encode(source: ObjectNode, outbound: ObjectNode, cross: Boolean = true): ByteArray? =
        OutboundRequestDelta.encode(mapper, "source-A", "provider-model", source, outbound,
            mapper.writeValueAsBytes(outbound), if (cross) conversion else null)

    @Test fun `template references preserve numeric object keys, schema refs, explicit nulls and wire decimals`() {
        val source = mapper.createObjectNode()
        val schema = source.putObject("tools").putObject("0")
        schema.put("\$ref", "#/definitions/weather").put("description", prompt)
        source.putArray("history").add(prompt).add(prompt)
        val target = mapper.createObjectNode().putNull("optional")
        target.putArray("contents").addObject().put("text", prompt)
        target.putObject("declaration").set("input_schema", schema.deepCopy())
        target.put("temperature", BigDecimal("0.123456789012345678901234567890100"))
        val expected = mapper.writeValueAsBytes(target)
        val encoded = checkNotNull(encode(source, target))
        val changes = mapper.readTree(encoded) as ObjectNode
        assertFalse(encoded.decodeToString().contains(prompt))
        assertTrue(changes.path("template").path("optional").isNull)
        assertEquals(mapper.readTree("""["tools","0"]"""), changes.path("refs").last().path("from"))
        assertArrayEquals(expected, OutboundRequestDelta.restore(mapper, changes, source))
        assertArrayEquals(expected, OutboundRequestDelta.restore(mapper, changes, source))
        assertNull(OutboundRequestDelta.restore(mapper, changes.deepCopy().put("sha256", "wrong"), source))
        assertNull(OutboundRequestDelta.restore(mapper, changes, mapper.createObjectNode()))
    }

    @Test fun `references cannot confuse an array index with an object key or write through another reference`() {
        val source = mapper.createObjectNode()
        val item = source.putArray("incoming").addObject().put("content", prompt).putNull("empty")
        val target = mapper.createObjectNode().set("result", item.deepCopy())
        val changes = mapper.readTree(checkNotNull(encode(source, target))) as ObjectNode
        val duplicate = changes.deepCopy()
        val refs = duplicate.get("refs") as ArrayNode
        refs.add(refs[0].deepCopy())
        assertNull(OutboundRequestDelta.restore(mapper, duplicate, source))
        val indexAsString = changes.deepCopy()
        (indexAsString.path("refs")[0] as ObjectNode).putArray("from").add("incoming").add("0")
        assertNull(OutboundRequestDelta.restore(mapper, indexAsString, source))
        val overlap = changes.deepCopy()
        val extra = (overlap.get("refs") as ArrayNode).addObject()
        extra.putArray("to").add("result").add("empty")
        extra.putArray("from").add("incoming").add(0).add("content")
        assertNull(OutboundRequestDelta.restore(mapper, overlap, source))
        assertTrue(item.path("empty").isNull)
        assertArrayEquals(mapper.writeValueAsBytes(source),
            OutboundRequestDelta.restore(mapper, mapper.readTree(checkNotNull(encode(source, source))) as ObjectNode, source))
    }

    @Test fun `unchanged nested field names in a different wire order keep the transmitted order`() {
        val source = mapper.createObjectNode()
        source.putObject("body").put("a", prompt).put("b", 1)
        val target = mapper.createObjectNode()
        target.putObject("renamed").put("b", 1).put("a", prompt)
        val changes = mapper.readTree(checkNotNull(encode(source, target))) as ObjectNode
        assertArrayEquals(mapper.writeValueAsBytes(target), OutboundRequestDelta.restore(mapper, changes, source))
        assertEquals(mapper.readTree("""["renamed","a"]"""), changes.path("refs")[0].path("to"))
    }

    @Test fun `native fields remain readable and neither format emits oversized or unprofitable evidence`() {
        val source = mapper.createObjectNode().put("content", prompt).put("model", "original")
        val target = source.deepCopy().put("model", "provider-model")
        val changes = mapper.readTree(checkNotNull(encode(source, target, false))) as ObjectNode
        assertTrue(changes.has("fields"))
        assertFalse(changes.has("refs"))
        assertArrayEquals(mapper.writeValueAsBytes(target), OutboundRequestDelta.restore(mapper, changes, source))
        target.put("new_data", "z".repeat(InferenceLog.PIECE_BYTES))
        for (cross in listOf(false, true)) {
            assertNull(encode(source, target, cross))
            assertNull(encode(source, mapper.createObjectNode().put("answer", "ok"), cross))
        }
    }

    @Test fun `a valid body at the write depth limit falls back to its wire bytes`() {
        val factory = JsonFactory.builder().streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(5).build()).build()
        val limited = JsonMapper.builder(factory).build()
        val source = limited.createObjectNode().put("prompt", prompt)
        val target = limited.createObjectNode().put("text", prompt)
        target.putObject("one").putObject("two").putObject("three").putObject("four").put("end", true)
        val wire = limited.writeValueAsBytes(target)
        assertNull(OutboundRequestDelta.encode(limited, "source", "m", source, target, wire, conversion))
    }
}
