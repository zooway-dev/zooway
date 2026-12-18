package org.zooway.protocol.batch

import org.zooway.common.tasks.BATCH_CHAT_PATH
import org.zooway.common.tasks.validBatchPathId
import org.zooway.protocol.TestProviders
import io.netty.buffer.PooledByteBufAllocator
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.core.io.buffer.NettyDataBufferFactory
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class BatchJsonlTest {
    private val mapper = JsonMapper.builder().build()
    private val jsonl = BatchJsonl(mapper)
    private val fileLine = """{"custom_id":"行一","method":"POST","url":"/v1/chat/completions","body":{"model":"public","messages":[{"role":"user","content":"wire"}],"extras":{"model":"public"}}}"""

    private fun bytes(body: ByteArray, chunk: Int = 5): Flux<DataBuffer> = Flux.range(0, (body.size + chunk - 1) / chunk).map { i ->
        DefaultDataBufferFactory.sharedInstance.wrap(body.copyOfRange(i * chunk, minOf(body.size, (i + 1) * chunk)))
    }

    private fun collect(body: Flux<DataBuffer>): List<ObjectNode> = body.map { buffer ->
        try { mapper.readTree(buffer.toString(Charsets.UTF_8)) as ObjectNode } finally { DataBufferUtils.release(buffer) }
    }.collectList().block()!!

    @Test fun `validate all fragmented UTF8 rows and only rewrite the selected model`(@TempDir temp: Path) {
        val target = temp.resolve("upload.jsonl")
        val json = fileLine + "\r\n" + fileLine.replace("行一", "行二")
        var validated = 0
        jsonl.prepare(bytes(json.toByteArray(), 1), target, "public", "wire") {
            assertEquals("public", it["model"].asString())
            validated++
        }.block()
        assertEquals(2, validated)
        val rows = Files.readAllLines(target).map(mapper::readTree)
        assertEquals(listOf("行一", "行二"), rows.map { it["custom_id"].asString() })
        rows.forEach {
            assertEquals("wire", it.at("/body/model").asString())
            assertEquals("public", it.at("/body/extras/model").asString())
        }
        val downloaded = collect(jsonl.download(bytes(Files.readAllBytes(target), 3), "public"))
        assertEquals(listOf("public", "public"), downloaded.map { it.at("/body/model").asString() })
        assertEquals("wire", downloaded.first().at("/body/messages/0/content").asString())
    }

    @Test fun `one thousand short UTF8 rows fund their actual file and executable limits`(@TempDir temp: Path) {
        val source = (1..1000).joinToString("\n") { fileLine.replace("行一","行$it").replace("wire","中文\\\"😀") }
        val target = temp.resolve("outgoing.jsonl")
        BatchFileEvidence().use { evidence ->
            jsonl.prepare(bytes(source.toByteArray(),4096),target,"public","actual",evidence,
                { it.put("max_tokens",16); 16L }) {}.block()
            val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target)))
            assertEquals(sha,evidence.seal())
            assertEquals(48000,Files.size(evidence.path))
            java.io.DataInputStream(Files.newInputStream(evidence.path).buffered()).use { input ->
                var total = 0L
                repeat(1000) {
                    input.skipNBytes(32)
                    val bound=input.readLong()
                    assertTrue(bound in "中文\\\"😀".toByteArray().size.toLong()..1500)
                    assertEquals(16,input.readLong())
                    total+=bound
                }
                assertTrue(total<1_500_000)
                assertEquals(-1,input.read())
            }
        }
    }

    @Test fun `reject late duplicate wrong model sampling options large line and invalid UTF8`(@TempDir temp: Path) {
        val target = temp.resolve("upload.jsonl")
        val kimi = TestProviders.batch.single { it.usageFormat == "kimi-chat" }.forProvider("kimi-official")
        val invalid = listOf(fileLine, fileLine.replace("行一", "行二").replace("\"model\":\"public\"", "\"model\":\"other\""),
            fileLine.replace("行一", "行二").replace("\"messages\"", "\"temperature\":1,\"messages\""),
            fileLine.replace("行一", "行二").replace("\"messages\"", "\"stream\":true,\"messages\""),
            fileLine.replace("行一", "行二").replace(BATCH_CHAT_PATH, "/v1/responses"), "null", "{} {}", "")
        for (last in invalid) {
            val body = (fileLine + "\n" + last + "\n").toByteArray()
            val failure = assertThrows(ResponseStatusException::class.java) {
                jsonl.prepare(bytes(body), target, "public", "wire", provider = kimi) {}.block()
            }
            assertEquals(HttpStatus.BAD_REQUEST, failure.statusCode)
        }
        val malformed = fileLine.toByteArray() + '\n'.code.toByte() + byteArrayOf(0xc0.toByte(), 0xae.toByte())
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) {
            jsonl.prepare(bytes(malformed), target, "public", "wire") {}.block()
        }.statusCode)
        assertEquals(HttpStatus.CONTENT_TOO_LARGE, assertThrows(ResponseStatusException::class.java) {
            BatchJsonl(mapper, 32).prepare(bytes(fileLine.toByteArray()), target, "public", "wire") {}.block()
        }.statusCode)
    }

    @Test fun `downloads preserve user fields and internal usage projection omits completion content`() {
        val rows = """{"custom_id":"ok","response":{"status_code":200,"body":{"id":"up-7","model":"wire","choices":[{"model":"wire","content":"private"}],"usage":{"prompt_tokens":12}}},"body":{"model":"extension"},"x":1.2345678901234567890123456789}
            |{"custom_id":"err","response":{"status_code":429,"body":{"error":{"message":"vendor"},"usage":{"prompt_tokens":3}}},"error":{"code":"busy"}}
            |{"custom_id":"empty","error":{"message":"unknown"}}""".trimMargin().toByteArray()
        val download = collect(jsonl.download(bytes(rows), "public"))
        assertEquals("public", download.first().at("/response/body/model").asString())
        assertEquals("wire", download.first().at("/response/body/choices/0/model").asString())
        assertEquals("extension", download.first().at("/body/model").asString())
        assertEquals("busy", download[1].at("/error/code").asString())
        val usage = collect(jsonl.usage(bytes(rows)) { raw -> mapper.createObjectNode().put("observed", raw?.get("prompt_tokens")?.intValue()) })
        assertEquals(listOf("ok", "err", "empty"), usage.map { it["customId"].asString() })
        assertEquals(listOf(200, 429), usage.take(2).map { it["statusCode"].intValue() })
        assertTrue(usage.last()["statusCode"].isNull)
        assertEquals(listOf(false, true, true), usage.map { it["failed"].booleanValue() })
        assertEquals("up-7", usage.first()["providerResponseId"].asString())
        assertEquals(3, usage[1].at("/reconciliation/observed").intValue())
        assertTrue(usage.last().at("/reconciliation/observed").isNull)
        assertFalse(usage.toString().contains("private"))
        assertFalse(validBatchPathId("../files/other"))
        assertTrue(validBatchPathId("file_A-12"))
    }

    @Test fun `large identifiers stay intact in downloads and have one bounded stable usage key`() {
        val id = "编号".repeat(300)
        val raw = mapper.writeValueAsBytes(mapOf("custom_id" to id, "response" to null))
        assertEquals(id, collect(jsonl.download(bytes(raw), "public")).single()["custom_id"].asString())
        val report = collect(jsonl.usage(bytes(raw)) { mapper.createObjectNode() }).single()
        assertFalse(report.has("customId"))
        assertFalse(report["failed"].booleanValue())
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id.toByteArray())), report["customIdHash"].asString())
    }

    private fun byteSlices(bytes: ByteArray): DataBuffer {
        val factory = NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT)
        return factory.join(bytes.map { factory.allocateBuffer(1).write(it) })
    }

    @Test fun `split UTF8 and evidence use only readable bytes without advancing the buffer`() {
        val line = "{\"id\":\"中😀\"}\n"
        val bytes = line.toByteArray()
        val wire = byteSlices(byteArrayOf(1) + bytes + byteArrayOf(2))
        try {
            wire.readPosition(1).writePosition(1 + bytes.size)
            wire.readableByteBuffers().use { assertTrue(it.asSequence().count() > 1) }
            assertEquals(line, wire.decodeBatchUtf8())
            BatchFileEvidence().use { evidence ->
                evidence.row("row", mapper.createObjectNode(), wire, null, mapper)
                assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), evidence.seal())
            }
            assertEquals(1, wire.readPosition())
            assertEquals(1 + bytes.size, wire.writePosition())
        } finally {
            assertTrue(DataBufferUtils.release(wire))
        }
    }

    @Test fun `invalid continuation and truncated UTF8 across slices stay decoding failures`() {
        for (bytes in listOf(byteArrayOf(0xc3.toByte(), 0x28), "😀".toByteArray().copyOf(3))) {
            val wire = byteSlices(bytes)
            try {
                assertThrows(CharacterCodingException::class.java) { wire.decodeBatchUtf8() }
                assertEquals(0, wire.readPosition())
                assertEquals(bytes.size, wire.writePosition())
            } finally {
                assertTrue(DataBufferUtils.release(wire))
            }
        }
    }

    @Test fun `malformed output releases the pooled upstream chunk`() {
        val buffer = NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT).allocateBuffer(256).write(byteArrayOf(0xc0.toByte(), 10))
        val error = assertThrows(ResponseStatusException::class.java) { jsonl.download(Flux.just(buffer), "public").blockLast() }
        assertEquals(HttpStatus.BAD_GATEWAY, error.statusCode)
        assertEquals(0, buffer.nativeBuffer.refCnt())
    }
}
