package org.zooway.gateway.access

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.ExchangeStrategies
import reactor.core.publisher.Flux

internal class AccessSnapshotCapacityTest {
    private fun response(vararg chunks: String, limit: Int, declared: String? = null): ClientResponse {
        val codecs = ExchangeStrategies.builder().codecs { it.defaultCodecs().maxInMemorySize(limit) }.build()
        val builder = ClientResponse.create(HttpStatus.OK,codecs).header("Content-Type","application/json")
        if (declared != null) builder.header("Content-Length",declared)
        return builder.body(Flux.fromIterable(chunks.map { DefaultDataBufferFactory.sharedInstance.wrap(it.toByteArray()) })).build()
    }

    @Test fun `chunked snapshot counts decoded bytes and oversized bodies retain the configured failure`() {
        val measures = mutableListOf<Pair<Long,Boolean>>()
        val a = """{"keys":{},"teamModels":"""
        val b = "{}}"
        assertNotNull(readAccessSnapshot(response(a,b,limit=1024)) { size,ok -> measures += size to ok }.block())
        assertEquals(listOf((a.length+b.length).toLong() to true),measures)
        assertThrows(DataBufferLimitException::class.java) {
            readAccessSnapshot(response(a," ".repeat(64)+b,limit=32,declared="2048")) { size,ok -> measures += size to ok }.block()
        }
        assertEquals(2048L to false,measures.last())
    }
}
