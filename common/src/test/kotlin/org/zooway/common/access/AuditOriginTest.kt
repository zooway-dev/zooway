package org.zooway.common.access

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AuditOriginTest {
    @Test fun `an address and the unknown sentinel belong to one authenticated gateway request`() {
        val secret = "fixture-service-credential"
        for (address in listOf("192.0.2.10", "2001:db8::17", "")) {
            val header = AuditOrigin.sign(address, "request-a", secret).header
            assertEquals(address, AuditOrigin.verified(header, "request-a", secret))
            assertNull(AuditOrigin.verified(header, "request-b", secret))
            assertNull(AuditOrigin.verified(header, "request-a", "different-service"))
            assertNull(AuditOrigin.verified("192.0.2.77" + header.substringAfter(address), "request-a", secret))
        }
    }
}
