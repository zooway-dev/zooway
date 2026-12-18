package org.zooway.protocol.realtime

import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.HttpClientPools
import org.zooway.common.delegation.RealtimeFrameError
import org.zooway.protocol.TestProviders
import org.zooway.protocol.billing.ProtocolFundsControl
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.core.env.StandardEnvironment
import org.springframework.web.reactive.socket.WebSocketMessage
import tools.jackson.databind.json.JsonMapper

internal class FundedRealtimeTest {
    private val pools = HttpClientPools(StandardEnvironment())
    private val funds = ProtocolFundsControl(pools,
        ControlClientSettings(URI("http://127.0.0.1"), "fixture", Duration.ofSeconds(1), Duration.ofSeconds(1)))
    private val mapper = JsonMapper.builder().build()
    private val funding = RealtimeFunding(UUID.randomUUID(), UUID.randomUUID(), "r", "a", "model", "endpoint", Instant.EPOCH)
    private val vad = """{"type":"server_vad","silence_duration_ms":400}"""

    @AfterEach fun close() = pools.close()

    private fun session() = FundedRealtime(mapper, funding, funds, object : RealtimeEvents {
        override fun fromClient(frame: WebSocketMessage): String? = error("Unexpected client frame")
        override fun fromVendor(frame: WebSocketMessage): String? = error("Unexpected vendor frame")
        override fun localVendorFrame(frame: WebSocketMessage, textMessage: (String) -> WebSocketMessage): Nothing =
            error("Unexpected spooled vendor frame")
        override fun invalidFrame(frame: WebSocketMessage, client: Boolean) = error("Unexpected invalid frame")
        override fun fundedRound(id: String, round: Int) = error("Unexpected funded response")
        override fun end(reason: String) = error("Unexpected session end")
    }, RealtimeFunding.Limits(5, 30, 8), TestProviders.realtime.single().defaultVadSilenceMs)

    private fun updated(asked: String, received: String): FundedRealtime {
        val state = session()
        state.inspect("""{"type":"session.update","session":{"turn_detection":$asked}}""", client = true).block()
        state.inspect("""{"type":"session.updated","session":$received}""", client = false).block()
        return state
    }

    @Test fun `explicit manual mode accepts both its omitted and null acknowledgements`() {
        for (ack in listOf("{}", """{"turn_detection":null}""")) {
            updated("null", ack).inspect("""{"type":"input_audio_buffer.commit"}""", client = true).block()
        }
    }

    @Test fun `VAD requires confirmation of the requested silence duration`() {
        updated(vad, """{"turn_detection":$vad}""").inspect("""{"type":"response.cancel"}""", client = true).block()
        for (ack in listOf("{}", """{"turn_detection":null}""", """{"turn_detection":{"type":"server_vad","silence_duration_ms":800}}""")) {
            assertEquals(1008, assertThrows(RealtimeFrameError::class.java) { updated(vad, ack) }.closeStatus.code)
        }
    }

    @Test fun `a different turn mode or a missing session cannot confirm a manual update`() {
        for (ack in listOf("""{"turn_detection":$vad}""", "null")) {
            assertEquals(1008, assertThrows(RealtimeFrameError::class.java) { updated("null", ack) }.closeStatus.code)
        }
        val state = session()
        state.inspect("""{"type":"session.created","session":{"turn_detection":null}}""", client = false).block()
        state.inspect("""{"type":"session.update","session":{"voice":"Cherry"}}""", client = true).block()
        val error = assertThrows(RealtimeFrameError::class.java) {
            state.inspect("""{"type":"session.updated","session":{}}""", client = false).block()
        }
        assertEquals(1008, error.closeStatus.code)
    }
}
