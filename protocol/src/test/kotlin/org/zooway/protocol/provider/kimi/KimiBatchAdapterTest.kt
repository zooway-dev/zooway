package org.zooway.protocol.provider.kimi

import org.zooway.protocol.batch.BatchProviderAdapter
import org.zooway.protocol.lifecycle.TaskCreationWindow
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.json.JsonMapper

internal class KimiBatchAdapterTest {
    private val mapper = JsonMapper.shared()
    private val adapter: BatchProviderAdapter = KimiBatchAdapter()
    private val official = adapter.forProvider("kimi-official")
    private val window = TaskCreationWindow(System.currentTimeMillis())

    @Test fun `mark only official creates and preserve caller metadata`() {
        val request = mapper.createObjectNode()
        val metadata = request.putObject("metadata").put("tag", "owner")
        val original = request.deepCopy()
        val compatible = adapter.forProvider("compatible-site")
        assertFalse(compatible.supportsCreateRecovery)
        compatible.mark(request, "attempt")
        assertEquals(original, request)
        assertNull(compatible.find("file", "attempt", window) { error("Unexpected supplier list") }.block())

        assertTrue(official.supportsCreateRecovery)
        official.mark(request, "attempt")
        assertEquals("attempt", metadata.path("_gateway_submission").asString(""))
        compatible.publicMetadata(request)
        assertTrue(metadata.has("_gateway_submission"))
        assertEquals(400, assertThrows(ResponseStatusException::class.java) {
            official.mark(request, "replacement")
        }.statusCode.value())
        official.publicMetadata(request)
        assertEquals(original, request)

        repeat(15) { metadata.put("field-$it", "value") }
        val full = request.deepCopy()
        official.mark(request, "attempt")
        assertEquals(full, request)
    }

    @Test fun `recover only an unambiguous receipt for the same upload attempt and dispatch window`() {
        fun page(id: String, attempt: String, created: Long, more: Boolean, file: String = "file") = mapper.createObjectNode().apply {
            put("has_more", more)
            putArray("data").addObject().put("id", id).put("input_file_id", file).put("created_at", created)
                .putObject("metadata").put("_gateway_submission", attempt)
        }
        val start = window.from.epochSecond
        val id = official.find("file", "attempt", window) { after ->
            when (after) {
                null -> Mono.just(page("old", "attempt", start - 1, true))
                "old" -> Mono.just(page("other", "other-attempt", start, true))
                "other" -> Mono.just(page("another-file", "attempt", start, true, "different-file"))
                "another-file" -> Mono.just(page("accepted", "attempt", start, false))
                else -> error("Unexpected cursor")
            }
        }.block()
        assertEquals("accepted", id)
        assertEquals(502, assertThrows(ResponseStatusException::class.java) {
            official.find("file", "attempt", window) { after ->
                Mono.just(if (after == null) page("first", "attempt", start, true) else page("second", "attempt", start, false))
            }.block()
        }.statusCode.value())
    }
}
