package org.zooway.control.catalog

import org.zooway.control.catalog.channel.CatalogItemService
import org.zooway.control.catalog.imports.ChannelImportRequest
import org.zooway.common.credentials.CredentialKeyring
import org.zooway.control.PostgresFixture
import org.zooway.control.audit.beginOperatorAudit
import org.zooway.control.audit.finishOperatorAudit
import org.zooway.control.config.SystemConfigRepo
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.server.ResponseStatusException

internal class ManagedCatalogKeysTest {
    private fun material(byte: Int) = Base64.getEncoder().encodeToString(ByteArray(32) { byte.toByte() })
    private fun store(pg: PostgresFixture, key: String?) = CatalogFixture(pg.db, pg.tx, CredentialKeyring.parse(key))
    private fun registeredKeys(pg: PostgresFixture) = pg.db.queryForObject("""SELECT count(*)
        FROM system_config CROSS JOIN jsonb_object_keys(value) WHERE config_key='credential_keys'""", Int::class.java)
    private fun secret() = "sk-" + UUID.randomUUID()
    private val provider = "kimi-official"
    private val endpoint = "kimi-k31-pro"

    @Test fun `first setup cannot rotate credentials or follow a changed supplier address`() {
        PostgresFixture.dml().use { pg ->
            val catalog = store(pg, material(1))
            val admin = catalog.items
            fun revision() = catalog.listings.detail("providers", provider)["catalogRevision"] as Long
            fun install(expected: Long, value: String) = admin.provider(provider, CatalogParty(managedApiKey = value),
                onlyIfUnconfigured = true, expectedRevision = expected)
            fun rejected(expected: Long) {
                val error = assertThrows(ResponseStatusException::class.java) { install(expected, secret()) }
                assertEquals(HttpStatus.CONFLICT, error.statusCode)
            }

            val before = revision()
            admin.provider(provider, CatalogParty(baseUrl = "https://provider.example"))
            rejected(before)
            assertEquals("none", catalog.listings.detail("providers", provider)["credentialMode"])
            val reviewed = revision()
            val first = secret()
            install(reviewed, first)
            rejected(reviewed)
            rejected(revision())
            assertEquals(CredentialKeyring.mask(first), catalog.listings.detail("providers", provider)["credentialMask"])
            assertEquals(reviewed + 1, revision())
            admin.provider(provider, CatalogParty(apiKeyEnv = "QA_EXISTING_KEY"))
            rejected(revision())
            assertEquals("QA_EXISTING_KEY", catalog.listings.detail("providers", provider)["apiKeyEnv"])
        }
    }

    @Test fun `page edits preserve clear or replace credentials and snapshots carry only the sealed entity`() {
        PostgresFixture.dml().use { pg ->
            val store = store(pg, material(1))
            val admin = store.items
            val snapshots = store.runtime
            val token = secret()
            val input = pg.mapper.readValue(pg.mapper.writeValueAsBytes(mapOf("managedApiKey" to token)), CatalogParty::class.java)
            assertEquals(token, input.managedApiKey)
            assertFalse(pg.mapper.writeValueAsString(input).contains(token))
            assertFalse(input.toString().contains(token))
            admin.provider(provider, input)
            val detail = store.listings.detail("providers", provider)
            assertEquals("managed", detail["credentialMode"])
            assertNull(detail["apiKeyEnv"])
            assertEquals(CredentialKeyring.mask(token), detail["credentialMask"])
            assertFalse("credentialFingerprint" in detail)
            assertEquals("v1", detail["credentialKeyVersion"])
            assertFalse(detail.keys.any { it.contains("cipher", true) || it == "managedApiKey" })
            val published = snapshots.snapshot { false }.second!!
            val envelope = published.providers().single { it.id() == provider }.managedCredential()!!
            val localKeys = CredentialKeyring.parse(material(1))
            val check = localKeys.keyCheck("v1")
            assertEquals(mapOf("v1" to check), published.credentialKeyChecks())
            val verified = localKeys.verify(envelope.version(), published.credentialKeyChecks().getValue(envelope.version()))
            assertEquals(token, verified.open("provider", provider, envelope))
            assertFalse(pg.mapper.writeValueAsString(published).contains(token))
            admin.provider(provider, CatalogParty(name = "a renamed provider", managedApiKey = null))
            assertEquals(envelope, snapshots.snapshot { false }.second!!.providers().single { it.id() == provider }.managedCredential())
            val epToken = secret()
            admin.endpoint(endpoint, CatalogEndpoint(managedApiKey = epToken))
            assertEquals("managed", store.listings.detail("endpoints", endpoint)["credentialMode"])
            admin.endpoint(endpoint, CatalogEndpoint(enabled = true))
            val both = snapshots.snapshot { false }.second!!
            assertEquals(mapOf("v1" to check), both.credentialKeyChecks())
            val epSealed = both.endpoints().single { it.id() == endpoint }.managedCredential()!!
            assertEquals(epToken, verified.open("endpoint", endpoint, epSealed))
            admin.endpoint(endpoint, CatalogEndpoint(clearManagedApiKey = true))
            assertEquals("inherit", store.listings.detail("endpoints", endpoint)["credentialMode"])
            assertNull(snapshots.snapshot { false }.second!!.endpoints().single { it.id() == endpoint }.managedCredential())
            admin.provider(provider, CatalogParty(apiKeyEnv = "TEST_SUPPLIER_TOKEN"))
            val env = store.listings.detail("providers", provider)
            assertEquals("env", env["credentialMode"])
            assertEquals("TEST_SUPPLIER_TOKEN", env["apiKeyEnv"])
            assertNull(env["credentialMask"])
            assertNull(snapshots.snapshot { false }.second!!.providers().single { it.id() == provider }.managedCredential())
        }
    }

    @Test fun `replicas pin each version and conditional snapshots reject missing or mismatched keys`() {
        PostgresFixture.dml().use { pg ->
            val missing = store(pg, null)
            val unconfigured = missing.runtime
            unconfigured.checkCredentialKeys()
            assertNull(unconfigured.credentialProblem)
            val adminMissing = missing.items
            assertTrue(assertThrows(ResponseStatusException::class.java) {
                adminMissing.provider(provider, CatalogParty(managedApiKey = secret()))
            }.reason!!.contains("init-env"))
            val v1 = store(pg, material(1))
            v1.items.provider(provider, CatalogParty(managedApiKey = secret()))
            val wrong = store(pg, material(2))
            for (replica in listOf(missing, wrong)) {
                val snapshots = replica.runtime
                snapshots.checkCredentialKeys()
                assertTrue(snapshots.credentialProblem!!.contains("ZOOWAY_CREDENTIAL_KEY"))
                assertEquals(HttpStatus.SERVICE_UNAVAILABLE,
                    assertThrows(ResponseStatusException::class.java) { snapshots.snapshot { true } }.statusCode)
            }
            val before = v1.runtime.snapshot { false }
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException::class.java) {
                wrong.items.provider(provider, CatalogParty(managedApiKey = secret()))
            }.statusCode)
            assertEquals(before.first, v1.runtime.snapshot { false }.first)
            val rotated = store(pg, "v2:${material(2)},v1:${material(1)}")
            val admin = rotated.items
            admin.endpoint(endpoint, CatalogEndpoint(managedApiKey = secret()))
            val mixed = rotated.runtime.snapshot { false }.second!!
            assertEquals("v1", mixed.providers().single { it.id() == provider }.managedCredential().version())
            assertEquals("v2", mixed.endpoints().single { it.id() == endpoint }.managedCredential().version())
            val onlyNew = store(pg, "v2:${material(2)}").runtime
            assertThrows(ResponseStatusException::class.java) { onlyNew.snapshot { true } }
            admin.provider(provider, CatalogParty(managedApiKey = secret()))
            assertNull(onlyNew.snapshot { true }.second)
            assertNull(onlyNew.credentialProblem)
            assertEquals(2, registeredKeys(pg))
            assertEquals(CredentialKeyring.parse(material(1)).keyCheck("v1"),
                pg.db.queryForObject("SELECT value->'v1'->>'keyCheck' FROM system_config WHERE config_key='credential_keys'",
                    String::class.java))
        }
    }

    @Test fun `only one of two replicas with different first keys can register a version`() {
        PostgresFixture.dml().use { pg ->
            val start = CountDownLatch(1)
            val waiting = CountDownLatch(2)
            val candidates = (1..2).map { key -> store(pg, material(key)).items }
            val results = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val writes = candidates.mapIndexed { i, admin ->
                    executor.submit<Int> { compete(admin, i, waiting, start) }
                }
                try { assertTrue(waiting.await(10, TimeUnit.SECONDS)) } finally { start.countDown() }
                writes.map { it.get(10, TimeUnit.SECONDS) }
            }
            assertEquals(listOf(204, 409), results.sorted())
            val winner = results.indexOf(204)
            val saved = pg.db.queryForList("SELECT id FROM catalog_provider WHERE name='Competing'", String::class.java)
            assertEquals(listOf("competing-$winner"), saved)
            assertNull(store(pg, material(winner + 1)).runtime.snapshot { true }.second)
            assertEquals(1, registeredKeys(pg))
        }
    }

    @Test fun `first credential registration races independently of catalog and an existing version needs no row lock`() {
        PostgresFixture.dml().use { pg ->
            val start = CountDownLatch(1)
            val checks = (1..2).map { CredentialKeyring.parse(material(it)).keyCheck("v1") }
            fun register(candidate: String): String {
                check(start.await(10, TimeUnit.SECONDS))
                return pg.tx.execute { SystemConfigRepo(pg.db).registerKey("v1", candidate) }
            }
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val writes = checks.map { candidate -> executor.submit<String> { register(candidate) } }
                val winner = pg.tx.execute {
                    ModelCatalogRepo(pg.db).lockRevision()
                    start.countDown()
                    writes.map { it.get(10, TimeUnit.SECONDS) }.distinct().single()
                }!!
                assertTrue(winner in checks)
                assertEquals(1, registeredKeys(pg))
                val other = checks.single { it != winner }
                pg.tx.executeWithoutResult {
                    pg.db.queryForObject("SELECT config_key FROM system_config WHERE config_key='credential_keys' FOR UPDATE",
                        String::class.java)
                    assertEquals(winner, executor.submit<String> { register(other) }.get(10, TimeUnit.SECONDS))
                }
            }
        }
    }

    private fun compete(admin: CatalogItemService, i: Int, waiting: CountDownLatch, start: CountDownLatch): Int {
        waiting.countDown()
        check(start.await(10, TimeUnit.SECONDS))
        return try {
            admin.provider("competing-$i", CatalogParty(name = "Competing", managedApiKey = secret()))
            204
        } catch (error: ResponseStatusException) { error.statusCode.value() }
    }

    @Test fun `bulk preview rolls back and the single permanent audit records only masked changes`() {
        PostgresFixture.dml().use { pg ->
            val store = store(pg, material(1))
            val importer = store.importer(pg.mapper)
            val token = secret()
            val raw = mapOf("kind" to "provider", "id" to "credential-import", "config" to
                mapOf("name" to "New provider", "managedApiKey" to token))
            val preview = ChannelImportRequest(listOf(pg.mapper.readTree(pg.mapper.writeValueAsBytes(raw))))
            assertFalse(preview.toString().contains(token))
            val dry = importer.execute(preview, preview.rows())
            assertTrue(dry.items.single().valid)
            assertFalse(dry.applied)
            assertEquals(0, registeredKeys(pg))
            val applied = audited(pg) { assertTrue(importer.execute(preview.copy(dryRun = false), preview.rows()).applied) }
            assertEquals("set", applied.at("/credentials/0/action").asString())
            assertFalse(applied.toString().contains(token))
            val admin = store.items
            val next = secret()
            val rotation = audited(pg) { admin.provider("credential-import", CatalogParty(managedApiKey = next)) }
            assertEquals(setOf("action", "mask", "fingerprint"), rotation.propertyNames().toSet())
            assertEquals("rotate", rotation.path("action").asString())
            assertEquals(CredentialKeyring.mask(next), rotation.path("mask").asString())
            val clear = audited(pg) { admin.provider("credential-import", CatalogParty(clearManagedApiKey = true)) }
            assertEquals("clear", clear.path("action").asString())
            assertEquals(CredentialKeyring.fingerprint(next), clear.path("fingerprint").asString())
            assertFalse(clear.toString().contains(next))
        }
    }

    @Test fun `mutually exclusive changes and master key environment references are rejected`() {
        PostgresFixture.dml().use { pg ->
            val admin = store(pg, material(1)).items
            for (input in listOf(CatalogParty(apiKeyEnv = "EXAMPLE_TOKEN", managedApiKey = secret()),
                CatalogParty(managedApiKey = secret(), clearManagedApiKey = true),
                CatalogParty(apiKeyEnv = "zooway_credential_key"), CatalogParty(managedApiKey = ""),
                CatalogParty(managedApiKey = "invalid value"))) {
                assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) {
                    admin.provider(provider, input)
                }.statusCode)
            }
            assertThrows(ResponseStatusException::class.java) { admin.vendor("a-vendor", CatalogParty(name = "Vendor", managedApiKey = secret())) }
            assertThrows(ResponseStatusException::class.java) { admin.endpoint(endpoint, CatalogEndpoint(apiKeyEnv = CredentialKeyring.ENV)) }
            assertEquals(0, registeredKeys(pg))
        }
    }

    private fun audited(pg: PostgresFixture, operation: () -> Unit): tools.jackson.databind.JsonNode {
        val req = MockHttpServletRequest("PUT", "/admin/catalog")
        val original = RequestContextHolder.getRequestAttributes()
        val local = ServletRequestAttributes(req)
        RequestContextHolder.setRequestAttributes(local)
        return try {
            val attempt = pg.db.beginOperatorAudit(req, UUID.randomUUID(), "catalog", "/admin/catalog", "")
            operation()
            pg.db.finishOperatorAudit(attempt, 200)
            pg.mapper.readTree(pg.db.queryForObject("SELECT summary FROM operator_audit WHERE id=? AND create_time=?",
                String::class.java, attempt.id, attempt.created)!!)
        } finally {
            local.requestCompleted()
            RequestContextHolder.setRequestAttributes(original)
        }
    }
}
