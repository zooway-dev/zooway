package org.zooway.protocol.llm.sse

import java.security.MessageDigest
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/** Coordinates name the original choice, content block or tool. Repeated string deltas share one builder. */
internal class AnswerParts(private val mapper: ObjectMapper, private val snapshots: Boolean, private val flush: () -> Unit) {
    private data class Part(val type: String, val path: String, val value: Any, val replace: Boolean = false)
    private val parts = arrayListOf<Part>()
    private val strings = mutableMapOf<Pair<String, String>, Part>()
    // Responses may repeat a whole item at .done and again at response.completed after its text was checkpointed.
    // A capped digest per active field recognizes identical snapshots without retaining the original answer in heap.
    private val hashBuffer = if (snapshots) ByteArray(1024) else ByteArray(0)
    private val digests = mutableMapOf<Pair<String, String>, MessageDigest>()
    private val reasons = linkedMapOf<String, String>()
    private var chars = 0
    private var flushed = false
    var sawFinish = false
        private set

    fun text(type: String, path: String, value: String?, snapshot: Boolean = false) {
        if (value.isNullOrEmpty()) return
        val key = type to path
        if (snapshots && digestMatches(key, value, snapshot)) return
        var current = strings[key]
        if (snapshot && current != null && !flushed) {
            val text = current.value as StringBuilder
            if (value.contentEquals(text)) return
            chars -= text.length
            text.setLength(0)
        } else if (snapshot && flushed) {
            // The authoritative final snapshot can correct deltas already delivered on earlier pages.
            current = null
        }
        if (current == null) {
            current = Part(type, path, StringBuilder(), snapshot && flushed)
            parts.add(current)
            strings[key] = current
        }
        (current.value as StringBuilder).append(value)
        chars += value.length
        checkSize()
    }

    private fun digestMatches(key: Pair<String,String>, value: String, snapshot: Boolean): Boolean {
        var digest = digests[key]
        if (digest == null) {
            if (digests.size >= 128) return false
            digest = MessageDigest.getInstance("SHA-256")
            digests[key] = digest
        } else if (snapshot) {
            val before = digest.digest()
            hashText(digest, value)
            val matches = MessageDigest.isEqual(before, digest.digest())
            hashText(digest, value)
            return matches
        }
        hashText(digest, value)
        return false
    }

    private fun hashText(digest: MessageDigest, value: String) {
        var size = 0
        for (char in value) {
            hashBuffer[size++] = (char.code ushr 8).toByte()
            hashBuffer[size++] = char.code.toByte()
            if (size == hashBuffer.size) { digest.update(hashBuffer); size = 0 }
        }
        if (size > 0) digest.update(hashBuffer, 0, size)
    }

    fun newRun(path: String, keep: String? = null) {
        if (keep != "text") strings.remove("text" to path)
        if (keep != "reasoning") strings.remove("reasoning" to path)
    }

    fun data(type: String, path: String, value: JsonNode?) {
        if (value == null || value.isNull) return
        parts.add(Part(type, path, value.deepCopy()))
        chars += value.toString().length
        checkSize()
    }

    fun reason(path: String, value: String?) {
        if (value.isNullOrBlank()) return
        sawFinish = true
        val previous = reasons.put(path, value)
        chars += value.length - (previous?.length ?: 0)
        if (reasons.size >= 64) flush() else checkSize()
    }

    /** Keep opaque provider extensions once. Known envelope/usage fields and their answer text are stored elsewhere. */
    fun extras(node: JsonNode?, path: String, vararg known: String) {
        if (node !is ObjectNode) return
        var extra: ObjectNode? = null
        for ((key, value) in node.properties()) {
            if (key in known || value.isNull) continue
            if (extra == null) extra = mapper.createObjectNode()
            extra.set(key, value)
        }
        if (extra != null) data("native", path, extra)
    }

    fun drainInto(record: ObjectNode) {
        val array = record.putArray("parts")
        for (part in parts) {
            val row = array.addObject().put("type", part.type).put("at", part.path)
            when (val value = part.value) {
                is StringBuilder -> row.put("value", value.toString())
                is JsonNode -> row.set("value", value)
            }
            if (part.replace) row.put("op", "replace")
        }
        val finish = record.putObject("finishReasons")
        reasons.forEach { (key, value) -> finish.put(key, value) }
        parts.clear()
        reasons.clear()
        strings.clear()
        chars = 0
        flushed = true
    }

    private fun checkSize() {
        // The crossing event is bounded by the native adapter (256 KiB or 8 MiB).
        if (chars >= 8192 || parts.size >= 128) flush()
    }
}
