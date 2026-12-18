package org.zooway.protocol.media

import org.zooway.common.delegation.MediaJson
import org.zooway.common.delegation.ProviderTaskError
import org.zooway.common.media.MediaApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import tools.jackson.core.StreamReadConstraints
import tools.jackson.databind.json.JsonMapper

internal class MediaJsonTest {
    private val mapper = JsonMapper.builder().build()

    @Test fun onlyTheSelectedPollingFormatMayTreatAnErrorAsATask() {
        val provider = MediaResponseReader(mapper, 65536)
        val json = """{"id":"task1","status":"failed","error":{"message":"failed"}}"""
        fun read(poll: MediaTaskFields?) =
            provider.reply(ClientResponse.create(HttpStatus.OK).body(json).build(), poll, asyncCreate = false).block()!!
        val video = testMediaHandlers.getValue(MediaApi.ARK_VIDEO).taskFields
        val reply = read(video)
        assertEquals(HttpStatus.OK, reply.status)
        assertEquals("FAILED", video.status(reply.json, false))
        assertEquals(HttpStatus.BAD_GATEWAY, read(null).status)
        assertEquals(HttpStatus.BAD_GATEWAY, read(testMediaHandlers.getValue(MediaApi.VIDEO).taskFields).status)
    }

    @Test fun `only a completed provider error can authorize a creation retry`() {
        val provider = MediaResponseReader(mapper, 128 * 1024)
        val codec = MediaJson(mapper, 128 * 1024)
        val body = mapper.writeValueAsString(mapOf("details" to "x".repeat(70_000),
            "error" to mapOf("message" to "队列已满 sample-credential"), "request_id" to "native"))
        val native = ClientResponse.create(HttpStatus.GATEWAY_TIMEOUT)
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header(ProviderTaskError.HEADER, "429").body(body).build()
        val embedded = provider.reply(native, poll = null, asyncCreate = true, credential = "sample-credential").block()!!
        assertEquals(504, embedded.providerStatus)
        assertEquals("队列已满 …", embedded.providerMessage)
        assertEquals("native", embedded.providerRequestId)

        val delegated = ClientResponse.create(HttpStatus.GATEWAY_TIMEOUT)
            .header(ProviderTaskError.HEADER, embedded.providerError!!.headerValue()).body(body).build()
        val remote = codec.delegationReply(delegated).block()!!
        assertEquals(embedded.providerStatus, remote.providerStatus)
        assertEquals(embedded.providerMessage, remote.providerMessage)
        val localTimeout = ClientResponse.create(HttpStatus.GATEWAY_TIMEOUT).body(body).build()
        assertNull(codec.delegationReply(localTimeout).block()!!.providerStatus)

        val chunk = DefaultDataBufferFactory.sharedInstance.wrap(body.toByteArray())
        val interrupted = ClientResponse.create(HttpStatus.GATEWAY_TIMEOUT)
            .body(Flux.concat(Flux.just<DataBuffer>(chunk), Flux.error(IllegalStateException("connection reset")))).build()
        assertThrows(IllegalStateException::class.java) { provider.reply(interrupted, null, true).block() }
    }

    @Test fun `a native HTTP 200 error envelope keeps its actual status and a bounded message`() {
        val provider = MediaResponseReader(mapper, 65536)
        val message = "x".repeat(1021) + "\u0000y🤖more"
        val body = mapper.writeValueAsString(mapOf("code" to "busy", "message" to message))
        val reply = provider.reply(ClientResponse.create(HttpStatus.OK).body(body).build(), null, true).block()!!
        assertEquals(HttpStatus.BAD_GATEWAY, reply.status)
        assertEquals(200, reply.providerStatus)
        assertEquals("x".repeat(1021) + " y", reply.providerMessage)
    }

    @Test fun `plain text can match a retry rule and unrelated JSON fields stay out of the message`() {
        val provider = MediaResponseReader(mapper, 65536)
        val plain = ClientResponse.create(HttpStatus.SERVICE_UNAVAILABLE)
            .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_PLAIN_VALUE).body("capacity exhausted").build()
        assertEquals("capacity exhausted", provider.reply(plain, null, true).block()!!.providerMessage)
        val error = ClientResponse.create(HttpStatus.SERVICE_UNAVAILABLE)
            .body("""{"details":{"message":"echoed input"},"request":{"token":"private"}}""").build()
        val result = provider.reply(error, null, true).block()!!
        assertEquals(503, result.providerStatus)
        assertNull(result.providerMessage)
    }

    @Test fun `a single inline image may use the declared document budget`() {
        val length = StreamReadConstraints.DEFAULT_MAX_STRING_LEN + 32
        val text = "Z".repeat(length)
        val bytes = """{"image":"data:image/png;base64,$text"}""".toByteArray()
        fun input() = Flux.just<DataBuffer>(DefaultDataBufferFactory.sharedInstance.wrap(bytes))
        val value = MediaJson(mapper, bytes.size).request(input()).block()!!
        val image = value.path("image")
        assertTrue(image.isString)
        assertEquals(length + "data:image/png;base64,".length, image.stringValue().length)
        val error = assertThrows(ResponseStatusException::class.java) { MediaJson(mapper, bytes.size - 1).request(input()).block() }
        assertEquals(HttpStatus.CONTENT_TOO_LARGE, error.statusCode)
    }
}
