package org.zooway.common.lifecycle

import org.zooway.common.config.NodeSettings
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class InFlightDrainTest {
    @Test fun `flush active streams once and flush late provider headers immediately`() {
        val calls = InFlightCalls(NodeSettings("protocol", "protocol", "p1", "remote", false, "", Duration.ofSeconds(15), 4))
        val flushed = mutableListOf<String>()
        calls.onDrain { flushed += "already closed" }.dispose()
        val active = calls.onDrain { flushed += "active" }
        calls.drain {}
        calls.onDrain { flushed += "late headers" }.dispose()
        active.dispose()
        calls.drain {}
        assertEquals(listOf("active", "late headers"), flushed)
    }
}
