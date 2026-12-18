package org.zooway.common.billing.measurement

import org.zooway.common.billing.measurement.InferenceMeasure.Basis
import org.zooway.common.catalog.InferenceApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Base64
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** Control receives measurements, not prompts or audio. Only the pricing convention approved for
 * this endpoint may promote one of these candidate bounds to an actual financial authorization. */
fun measureInference(api: InferenceApi, body: ObjectNode, recording: ByteArray? = null): InferenceMeasure? {
    return when (api) {
        InferenceApi.EMBEDDINGS -> embeddingMeasure(body.path("input"))
        InferenceApi.RERANK -> searchMeasure(body)
        InferenceApi.SPEECH -> body.get("input")?.takeIf { it.isString && it.stringValue().isNotEmpty() }?.stringValue()?.let {
            InferenceMeasure(Basis.CHARACTERS, it.codePointCount(0, it.length).toLong(), 1)
        }
        InferenceApi.TRANSCRIPTIONS, InferenceApi.TRANSLATIONS -> {
            val audio = body.path("input_audio")
            val data = audio.get("data")?.takeIf { it.isString }?.stringValue()?.takeIf(String::isNotEmpty) ?: return null
            val seconds = when {
                audio.path("format").asString("") != "wav" -> null
                recording != null -> pcmWavSeconds(recording)
                else -> pcmWavSeconds(data)
            }
            if (seconds != null) InferenceMeasure(Basis.AUDIO_SECONDS, seconds, 1) else InferenceMeasure(Basis.SINGLE_RECORDING, 1, 1)
        }
    }
}

private fun embeddingMeasure(input: JsonNode): InferenceMeasure? {
    if (input.isString) {
        val text = input.stringValue()
        if (text.isEmpty()) return null
        return InferenceMeasure(Basis.TEXT_BYTES, utf8Bytes(text), 1)
    }
    if (!input.isArray || input.isEmpty) return null
    val first = input[0]
    if (first.isString) {
        var bytes = 0L
        for (item in input) {
            if (!item.isString) return null
            val text = item.stringValue()
            if (text.isEmpty()) return null
            bytes += utf8Bytes(text)
        }
        return InferenceMeasure(Basis.TEXT_BYTES, bytes, input.size())
    }
    if (first.isArray && input.all { it.isArray && !it.isEmpty && it.all(JsonNode::isIntegralNumber) })
        return InferenceMeasure(Basis.TOKEN_IDS, input.sumOf { it.size().toLong() }, input.size())
    if (input.all(JsonNode::isIntegralNumber)) return InferenceMeasure(Basis.TOKEN_IDS, input.size().toLong(), 1)
    return null
}

// Count encoded bytes without copying each prompt. Budget three bytes for an unmatched UTF-16 surrogate.
private fun utf8Bytes(text: String): Long {
    var bytes = 0L
    var index = 0
    while (index < text.length) {
        val cp = text.codePointAt(index)
        bytes += when { cp < 0x80 -> 1; cp < 0x800 -> 2; cp <= 0xffff -> 3; else -> 4 }
        index += Character.charCount(cp)
    }
    return bytes
}

private fun normalizedTokenBound(text: String): Long {
    var pos = 0
    var normalized = 0L
    // Compatibility decomposition can expand a Unicode character. A bounded slice also
    // bounds that temporary allocation. Combining-mark reordering does not change byte counts.
    while (pos < text.length) {
        var end = minOf(pos + 1024, text.length)
        if (end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        val slice = text.substring(pos, end)
        normalized += utf8Bytes(Normalizer.normalize(slice, Normalizer.Form.NFKD))
        pos = end
    }
    return maxOf(utf8Bytes(text), normalized)
}

private fun searchMeasure(body: ObjectNode): InferenceMeasure? {
    val query = body.get("query")?.takeIf { it.isString }?.stringValue() ?: return null
    val docs = body.path("documents")
    if (query.isBlank() || !docs.isArray || docs.isEmpty) return null
    // Operators opt this endpoint into Cohere's contract: up to 100 billable chunks per search
    // unit, 500 tokens including the query per chunk. Allow for special tokens and normalization.
    val documentRoom = 500 - 8 - normalizedTokenBound(query)
    if (documentRoom < 1) return null
    var chunks = 0L
    for (doc in docs) {
        if (!doc.isString) return null
        val maximumTokens = normalizedTokenBound(doc.stringValue())
        // Long documents may split before the 500-token boundary. At worst each new
        // chunk covers one new document token; grouping 100 chunks still bills one unit.
        chunks += if (maximumTokens <= documentRoom) 1L else maximumTokens
    }
    return InferenceMeasure(Basis.SEARCH_UNITS, Math.ceilDiv(chunks, 100L), docs.size())
}

internal fun pcmWavSeconds(bytes: ByteArray): Long? = pcmWavSeconds(bytes.size) { offset, count ->
    ByteBuffer.wrap(bytes, offset, count).slice().order(ByteOrder.LITTLE_ENDIAN)
}

// Gateway already has Base64 for delegation. Only decode the chunk headers here. Protocol
// validates the entire encoding once and repeats the same measurement on the exact bytes it sends.
private fun pcmWavSeconds(encoded: String): Long? {
    if (encoded.length > ((MAX_AUDIO_BYTES + 2) / 3) * 4 || encoded.length % 4 == 1) return null
    val padding = when { encoded.endsWith("==") -> 2; encoded.endsWith('=') -> 1; else -> 0 }
    if (padding > 0 && encoded.length % 4 != 0) return null
    val length = encoded.length * 3 / 4 - padding
    if (length !in 44..MAX_AUDIO_BYTES) return null
    return pcmWavSeconds(length) { offset, count ->
        val from = offset / 3 * 4
        val to = minOf(encoded.length, Math.ceilDiv(offset + count, 3) * 4)
        val block = try { Base64.getDecoder().decode(encoded.substring(from, to)) } catch (_: IllegalArgumentException) { null }
        if (block == null || block.size < offset % 3 + count) null
        else ByteBuffer.wrap(block, offset % 3, count).slice().order(ByteOrder.LITTLE_ENDIAN)
    }
}

/** Only PCM sample frames authorize seconds. Declared sizes, sample rate and block alignment must describe
 * the actual byte length. Ancillary chunks are skipped only when they cannot contain playable samples. */
private inline fun pcmWavSeconds(length: Int, read: (Int, Int) -> ByteBuffer?): Long? {
    if (length < 44) return null
    val riff = read(0, 12) ?: return null
    if (riff.getInt(0) != 0x46464952 || riff.getInt(8) != 0x45564157 || Integer.toUnsignedLong(riff.getInt(4)) != length - 8L) return null
    var pos = 12
    var byteRate = 0L
    var alignment = 0
    var dataSize = 0L
    while (pos <= length - 8) {
        val header = read(pos, 8) ?: return null
        val tag = header.getInt(0)
        val size = Integer.toUnsignedLong(header.getInt(4))
        pos += 8
        val next = pos + size + (size and 1)
        if (next > length) return null
        when (tag) {
            0x20746d66 -> { // fmt
                if (byteRate != 0L || size != 16L) return null
                val fmt = read(pos, 16) ?: return null
                if (fmt.getShort(0).toInt() != 1) return null
                val channels = fmt.getShort(2).toInt() and 0xffff
                val sampleRate = Integer.toUnsignedLong(fmt.getInt(4))
                val bits = fmt.getShort(14).toInt() and 0xffff
                if (channels < 1 || sampleRate < 1 || bits !in setOf(8, 16, 24, 32)) return null
                alignment = channels * (bits / 8)
                byteRate = sampleRate * alignment
                if ((fmt.getShort(12).toInt() and 0xffff) != alignment || Integer.toUnsignedLong(fmt.getInt(8)) != byteRate) return null
            }
            0x61746164 -> { // data
                if (byteRate == 0L || dataSize != 0L || size < alignment || size % alignment != 0L) return null
                dataSize = size
            }
            0x4b4e554a, 0x20444150 -> Unit // JUNK, PAD (ignored padding)
            0x5453494c -> if (size < 4 || read(pos, 4)?.getInt(0) != 0x4f464e49) return null // LIST/INFO metadata
            else -> return null // Additional playable segments (e.g. LIST/wavl) cannot be ignored.
        }
        pos = next.toInt()
    }
    return if (pos == length && dataSize > 0) Math.ceilDiv(dataSize, byteRate) else null
}

const val MAX_AUDIO_BYTES = 25 * 1024 * 1024
