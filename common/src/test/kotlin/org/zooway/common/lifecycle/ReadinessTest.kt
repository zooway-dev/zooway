package org.zooway.common.lifecycle

import org.zooway.common.config.NodeSettings
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.availability.ApplicationAvailabilityBean
import org.springframework.boot.availability.AvailabilityChangeEvent
import org.springframework.boot.availability.ReadinessState
import org.springframework.http.HttpStatus

internal class ReadinessTest {
    @Test
    fun `closing request admission prevents readiness even while the context still accepts traffic`() {
        val boot = ApplicationAvailabilityBean()
        boot.onApplicationEvent(AvailabilityChangeEvent(this, ReadinessState.ACCEPTING_TRAFFIC))
        val calls = InFlightCalls(NodeSettings("gateway", "gateway", "", "embedded", true, "",
            Duration.ofSeconds(15), 4))
        fun probe() = Readiness.response(boot, "admission".takeUnless { calls.isAccepting })

        assertEquals(HttpStatus.OK, probe().statusCode)
        calls.drain(Runnable {})
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, probe().statusCode)
        assertEquals(listOf("admission"), probe().body!!.missing)
    }
}
