package org.zooway.control.publishing

import org.zooway.control.http.ControlProblem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ModelApiAddressTest {
    @Test
    fun resolveClientExamplesFromTheSiteOrThePublishedDomain() {
        assertEquals("/gateway/", normalizedModelApiBase(" /gateway "))
        assertEquals("http://127.0.0.1:8080/gateway/v1/models",
            modelApiCheckUrl("/gateway/", "http://127.0.0.1:8080").toString())
        assertEquals("https://api.example.com/v1/models",
            modelApiCheckUrl(normalizedModelApiBase("https://api.example.com"), "https://portal.example.com").toString())
        assertEquals("https://api.example.com/edge/models/v1/models",
            modelApiCheckUrl(normalizedModelApiBase("/edge/models"), "https://api.example.com/").toString())
        assertEquals("http://[::1]:8080/v1/models", modelApiCheckUrl("/", "http://[::1]:8080").toString())
    }

    @Test
    fun rejectAmbiguousPrefixesAndRequireAnOriginOnlyForRelativeBases() {
        for (value in listOf("", "api", "//elsewhere", "ftp://host", "https://user@host",
            "https://host:0", "https://host:65536", "/gateway?key=x", "/gateway#part",
            "/a/../b", "/a/%2e%2e/b", "/a%5cb", "/a%2fb", "/a//b", "/x%0a", "/%252e", "/" + "a".repeat(2047))) {
            val error = assertThrows<ControlProblem>(value) { normalizedModelApiBase(value) }
            assertEquals("MODEL_API_BASE_INVALID", error.body.properties?.get("code"), value)
        }
        assertEquals("MODEL_API_ORIGIN_REQUIRED",
            assertThrows<ControlProblem> { modelApiCheckUrl("/gateway/", null) }.body.properties?.get("code"))
        for (origin in listOf("/portal", "https://tenant.example.com/portal/", "https://a:b@host")) {
            assertEquals("MODEL_API_ORIGIN_INVALID",
                assertThrows<ControlProblem> { modelApiCheckUrl("/gateway/", origin) }.body.properties?.get("code"))
        }
    }
}
