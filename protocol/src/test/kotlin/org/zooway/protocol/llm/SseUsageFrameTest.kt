package org.zooway.protocol.llm

import org.zooway.common.observability.AttemptRef
import org.zooway.protocol.llm.sse.SseEventReader
import org.zooway.protocol.llm.sse.SseEventResult
import org.zooway.protocol.llm.sse.SseInferenceLog
import java.io.ByteArrayOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class SseUsageFrameTest {
    @Test fun `only pure usage is hidden including its split CRLF`() {
        val out = ByteArrayOutputStream()
        val archive = SseInferenceLog(AttemptRef("request", "attempt"))
        val reader = SseEventReader(2048, true, { true }, archive,
            { _, data, _, _ -> SseEventResult(hide = data == "usage") })
        val pieces = listOf("data: usage\r\n\r", "\nid: progress\r\ndata: usage\r\n\r",
            "\nretry: 1000\ndata: usage\n\ndata: rest\n\n")
        for (piece in pieces) reader.accept(piece.toByteArray(), out::writeBytes)
        reader.end(out::writeBytes)
        archive.drain()
        assertEquals("id: progress\r\ndata: usage\r\n\r\nretry: 1000\ndata: usage\n\ndata: rest\n\n",
            out.toString(Charsets.UTF_8))
    }
}
