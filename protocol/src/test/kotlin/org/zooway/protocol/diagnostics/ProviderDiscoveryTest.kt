package org.zooway.protocol.diagnostics

import io.netty.buffer.PooledByteBufAllocator
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.NettyDataBufferFactory
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.ClientResponse
import reactor.core.publisher.Flux
import tools.jackson.databind.json.JsonMapper

internal class ProviderDiscoveryTest {
    private val mapper = JsonMapper.builder().build()

    @Test fun `unsupported models response releases only the WebClient reference even with the WebFlux discard hook`() {
        val buffer = NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT).allocateBuffer(64).write("<html>unsupported</html>".toByteArray())
        // Netty owns one reference and ReactorClientHttpResponse retains a second for WebClient.
        val native = buffer.nativeBuffer.retain()
        try {
            val body = Flux.just<DataBuffer>(buffer).concatWith(Flux.never())
            val reply = ClientResponse.create(HttpStatus.NOT_IMPLEMENTED).body(body).build()
            val failure = mapper.createObjectNode().put("ok", false).put("httpStatus", 501)
            val result = rejectDiscovery(reply, failure).doOnDiscard(DataBuffer::class.java, DataBufferUtils::release)
                .block(Duration.ofSeconds(2))
            assertEquals(failure, result)
            assertEquals(1, native.refCnt())
        } finally {
            if (native.refCnt() > 0) native.release(native.refCnt())
        }
    }

    @Test fun `keep unique sorted public model fields and redact reflected credentials`() {
        val result = discoveryModels(mapper, mapper.readTree("""{"data":[
            {"id":"z","owned_by":"owner","created":12,"private":"fixture-secret"},
            {"id":"a","owned_by":"prefix-fixture-secret","created":-2},
            {"id":"z","owned_by":"later-duplicate"},{"id":"abc-fixture-header"},{"id":"bad\nline"},
            {"id":42},{"id":" "},{"id":"b","created":9999999999999999999999999999}
        ]}"""), setOf("fixture-secret", "fixture-header"))
        assertEquals(mapper.readTree("""[{"id":"a"},{"id":"b"},{"id":"z","owned_by":"owner","created":12}]"""), result)
    }

    @Test fun `an empty list is distinct from an invalid upstream response`() {
        assertEquals(0, discoveryModels(mapper, mapper.readTree("""{"data":[]}"""), emptySet()).size())
        for (body in listOf("{}", """{"data":null}""", """{"data":"unavailable"}""")) {
            assertThrows(IllegalArgumentException::class.java) { discoveryModels(mapper, mapper.readTree(body), emptySet()) }
        }
    }
}
