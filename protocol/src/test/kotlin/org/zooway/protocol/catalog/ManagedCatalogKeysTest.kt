package org.zooway.protocol.catalog

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.credentials.CredentialKeyring
import org.zooway.common.credentials.SealedCredential
import org.zooway.protocol.TestProviders
import org.zooway.protocol.llm.usage.ProviderInspection
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import org.zooway.protocol.transport.upstreamEnvironment
import java.net.URI
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import tools.jackson.databind.json.JsonMapper

class ManagedCatalogKeysTest {
    private val ring = CredentialKeyring.parse("01".repeat(32))
    private val provider = RuntimeCatalog.Provider("supplier", null, null, ring.seal("provider", "supplier", "provider-token"))
    private fun endpoint(env: String? = null, key: SealedCredential? = null) = RuntimeCatalog.Endpoint("ep", "supplier", "model",
        null, null, emptySet(), "", emptyMap(), false, env, true, emptySet(), emptySet(), "passed", "", emptyMap(), 1L, emptyMap(), key)
    private fun catalog(row: RuntimeCatalog.Endpoint, party: RuntimeCatalog.Provider = provider,
                        checks: Map<String, String> = mapOf("v1" to ring.keyCheck("v1"))) =
        RuntimeCatalog(1, listOf(party), listOf(row), emptyList(), emptyList(), null, null, emptyList(), checks)
    private val mapper = JsonMapper.shared()
    private val credentials = TestProviders.credentials

    @Test fun `snapshots carry envelopes only and legacy snapshots without either credential still parse`() {
        val row = endpoint(key = ring.seal("endpoint", "ep", "private-token"))
        val json = mapper.writeValueAsString(catalog(row))
        assertFalse(json.contains("private-token"))
        assertFalse(json.contains("provider-token"))
        val loaded = mapper.readValue(json, RuntimeCatalog::class.java)
        val keys = ManagedCatalogKeys(loaded) { ring }
        assertNull(keys.issue)
        assertEquals("private-token", keys.forEndpoint(loaded.endpoints().single())!!.token())
        val old = mapper.readTree(json) as tools.jackson.databind.node.ObjectNode
        assertEquals(setOf("version", "ciphertext"), old.at("/providers/0/managedCredential").propertyNames().toSet())
        assertEquals(setOf("version", "ciphertext"), old.at("/endpoints/0/managedCredential").propertyNames().toSet())
        val check = ring.keyCheck("v1")
        assertEquals(mapOf("v1" to check), loaded.credentialKeyChecks())
        assertEquals(json.indexOf(check), json.lastIndexOf(check))
        old.remove("credentialKeyChecks")
        (old.path("providers").get(0) as tools.jackson.databind.node.ObjectNode).remove("managedCredential")
        (old.path("endpoints").get(0) as tools.jackson.databind.node.ObjectNode).remove("managedCredential")
        val legacy = mapper.readValue(mapper.writeValueAsString(old), RuntimeCatalog::class.java)
        assertTrue(legacy.credentialKeyChecks().isEmpty())
        assertFalse(mapper.writeValueAsString(legacy).contains("credentialKeyChecks"))
        assertNull(legacy.providers().single().managedCredential())
        assertNull(ManagedCatalogKeys(legacy) { CredentialKeyring.parse(null) }.issue)
    }

    @Test fun `envelopes without a registered check or with a conflicting check cannot open`() {
        val row = endpoint(key = ring.seal("endpoint", "ep", "own-token"))
        for (checks in listOf(emptyMap(), mapOf("v1" to ""), mapOf("v1" to "a".repeat(64)))) {
            val keys = ManagedCatalogKeys(catalog(row, checks = checks)) { ring }
            assertNotNull(keys.issue)
            assertThrows(IllegalArgumentException::class.java) { keys.forEndpoint(row)!!.token() }
        }
    }

    @Test fun `endpoint override beats provider and invalid key material never falls back to inheritance`() {
        val inherited = endpoint()
        assertEquals("provider-token", ManagedCatalogKeys(catalog(inherited)) { ring }.forEndpoint(inherited)!!.token())
        val ownEnv = endpoint(env = "OWN_TOKEN")
        assertNull(ManagedCatalogKeys(catalog(ownEnv)) { ring }.forEndpoint(ownEnv))
        val replaced = endpoint(key = ring.seal("provider", "supplier", "wrong-owner-token"))
        val corrupt = ManagedCatalogKeys(catalog(replaced)) { ring }
        assertNotNull(corrupt.issue)
        assertThrows(IllegalArgumentException::class.java) { corrupt.forEndpoint(replaced)!!.token() }
        for (other in listOf(CredentialKeyring.parse(null), CredentialKeyring.parse("02".repeat(32)))) {
            val stale = ManagedCatalogKeys(catalog(inherited)) { other }
            assertTrue(stale.issue!!.contains("ZOOWAY_CREDENTIAL_KEY"))
            assertThrows(IllegalArgumentException::class.java) { stale.forEndpoint(inherited)!!.token() }
        }
    }

    @Test fun `all static header forms use the managed value and redact it from the provider preview`() {
        val cases = mapOf(UpstreamAuth.BEARER to "Authorization", UpstreamAuth.X_API_KEY to "x-api-key", UpstreamAuth.GOOGLE_KEY to "x-goog-api-key")
        val uri = URI.create("https://example.invalid")
        for ((auth, header) in cases) {
            val target = UpstreamEndpoint("ep", "supplier", "model", null, uri, "", OutboundHeaders.compile("ep", emptyMap(), emptyMap()),
                UpstreamProxy(), auth, false, managedKey = "sensitive-test-input", authProvider = credentials.provider(auth))
            val wire = HttpHeaders()
            target.authProvider.authorize(target).block()!!.apply(wire, uri, byteArrayOf())
            val expected = if (auth == UpstreamAuth.BEARER) "Bearer sensitive-test-input" else "sensitive-test-input"
            assertEquals(expected, wire.getFirst(header))
            val preview = ProviderInspection(false)
            preview.headers(wire)
            assertEquals("[redacted]", preview.outboundHeaders.getValue(header))
            assertFalse(target.toString().contains("sensitive-test-input"))
        }
        val reserved = CredentialKeyring.ENV.lowercase()
        assertNull(upstreamEnvironment(reserved))
        assertFalse(UpstreamProxy(UpstreamProxy.Type.HTTP, "127.0.0.1", 8111, reserved, reserved).hasCredentials())
        for (auth in UpstreamAuth.entries) {
            assertThrows(IllegalArgumentException::class.java) { credentials.validate(auth, reserved, uri, uri, UpstreamProxy()) }
        }
    }
}
