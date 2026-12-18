package org.zooway.protocol.diagnostics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

internal class ProviderDiscoveryTest {
    private val mapper = JsonMapper.builder().build()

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
