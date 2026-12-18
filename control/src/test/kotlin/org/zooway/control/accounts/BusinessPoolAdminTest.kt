package org.zooway.control.accounts

import org.zooway.control.routing.pools.BusinessPoolConfig
import org.zooway.control.accounts.store.confirmAffinity
import org.zooway.control.catalog.CatalogAdministration
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.routing.pools.BusinessPoolManager
import org.zooway.control.routing.pools.BusinessPoolPreviewQuery
import org.zooway.control.routing.pools.BusinessPoolRepo
import org.zooway.control.routing.pools.BusinessPoolService
import org.zooway.control.api.admin.routing.BusinessPoolAdminController
import org.zooway.control.api.admin.catalog.CatalogAdminController
import org.zooway.control.api.internal.access.GatewayAccessController
import org.zooway.control.asTestOperator
import org.zooway.common.access.AccessSnapshot
import org.zooway.control.PostgresFixture
import org.zooway.control.catalog.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

internal fun PostgresFixture.businessPoolService() =
    BusinessPoolService(BusinessPoolPreviewQuery(db), BusinessPoolManager(BusinessPoolRepo(db), OperatorAuditRepo(db)))

internal class BusinessPoolAdminTest {
    private val adminToken = UUID.randomUUID().toString()
    private val serviceToken = UUID.randomUUID().toString()
    private val admin = MockHttpServletRequest().asTestOperator().apply { addHeader("Authorization", "Bearer $adminToken") }
    private val service = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $serviceToken") }
    private val team = UUID.randomUUID()
    private val key = UUID.randomUUID()
    private val api = "openai-chat"

    private fun setup(pg: PostgresFixture) {
        val user = UUID.randomUUID()
        pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'lab')", team)
        pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'member','unused')", user)
        pg.db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?)", user, team)
        pg.db.update("""INSERT INTO account_api_key(id,digest,name,user_id,team_id,retry_enabled,affinity_enabled)
            VALUES (?,?,'route',?,?,true,true)""", key, "1".repeat(64), user, team)
        pg.db.update("INSERT INTO pricing_group(id) VALUES ('enterprise')")
        pg.db.update("INSERT INTO pricing_team_terms(version_id,team_id,effective_at,group_id,tags) VALUES (?,?,now(),'enterprise','{}')",
            UUID.randomUUID(), team)
        val catalog = CatalogAdminController(CatalogTokens(adminToken, serviceToken), CatalogAdministration(CatalogDatabase(pg.db, pg.tx)))
        for (id in listOf("A", "B")) catalog.endpoint(admin, id, CatalogEndpoint("kimi-official", "kimi-k3", setOf(api)))
        pg.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id IN ('A','B')")
        catalog.publication(admin, "studio", CatalogPublication("kimi-k3", listOf(PublishedEndpoint("A"), PublishedEndpoint("B"))))
        pg.db.update("UPDATE account_team SET granted_models=ARRAY['studio'] WHERE id=?", team)
    }

    @Test fun `administrative changes reach the key snapshot and affinity stays separated by business`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            setup(pg)
            val fixture = AccountFixture(pg.db, pg.tx)
            val credentials = fixture.credentials(MockEnvironment().withProperty("control.accounts.admin-token", adminToken)
                .withProperty("control.accounts.service-token", serviceToken))
            val rules = BusinessPoolAdminController(credentials, pg.businessPoolService())
            val access = GatewayAccessController(credentials, fixture.gatewayAccess)
            val id = UUID.randomUUID()
            val config = BusinessPoolConfig("studio", api, listOf("B", "A"), groupId = "enterprise", businessId = "support")
            rules.save(admin, id, config)
            val snapshot = access.access(service).body!!
            assertEquals("enterprise", snapshot.keys().values.single().groupId())
            val groupPool = snapshot.businessPools().single()
            assertNull(groupPool.teamId())
            assertEquals("enterprise", groupPool.groupId())
            assertEquals(listOf("B", "A"), groupPool.endpoints())
            assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException::class.java) { rules.save(service, id, config) }.statusCode)
            assertThrows(DuplicateKeyException::class.java) { rules.save(admin, UUID.randomUUID(), config) }
            for (invalid in listOf(config.copy(endpoints = listOf("C")), config.copy(endpoints = listOf("A", "A")),
                    config.copy(teamId = team), config.copy(groupId = "missing"), config.copy(publicModel = "missing"),
                    config.copy(teamId = UUID.randomUUID(), groupId = null), config.copy(businessId = "support,offline"))) {
                assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException::class.java) { rules.save(admin, id, invalid) }.statusCode)
            }
            val canonical = "abcdef00-1111-2222-3333-444444444444"
            for (audience in listOf("team:", "team:bad", "team:" + canonical.uppercase(), "team:" + canonical.replace("-", ""),
                    "team:" + canonical.replace('a', 'z'), "group:", "unknown")) {
                assertThrows(DataIntegrityViolationException::class.java, {
                    pg.db.update("UPDATE routing_business_pool SET audience=? WHERE id=?", audience, id)
                }, audience)
            }
            rules.save(admin, id, config.copy(endpoints = listOf("A")))
            assertEquals(listOf("A"), access.access(service).body!!.businessPools().single().endpoints())
            access.remember(service, key, "studio", api, 1, AccessSnapshot.Preference("A"), "support")
            access.remember(service, key, "studio", api, 1, AccessSnapshot.Preference("B"))
            assertEquals("A", access.read(service, key, "studio", api, 1, "support").body!!.endpointId())
            assertEquals("B", access.read(service, key, "studio", api, 1).body!!.endpointId())
            assertNull(access.read(service, key, "studio", api, 1, "offline").body!!.endpointId())
            rules.remove(admin, id)
            assertTrue(access.access(service).body!!.businessPools().isEmpty())
            assertTrue(pg.db.queryForObject("SELECT deleted FROM routing_business_pool WHERE id=?", Boolean::class.java, id)!!)
        }
    }

    @Test fun `preview replaces only the draft and counts completed legacy requests once without publishing anything`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            setup(pg)
            val fixture = AccountFixture(pg.db, pg.tx)
            val credentials = fixture.credentials(MockEnvironment().withProperty("control.accounts.admin-token", adminToken)
                .withProperty("control.accounts.service-token", serviceToken))
            val rules = BusinessPoolAdminController(credentials, pg.businessPoolService())
            val id = UUID.randomUUID()
            val config = BusinessPoolConfig("studio", api, listOf("B", "A"), teamId = team, businessId = "support")
            val history = pg.requestHistory()
            assertEquals(0L, rules.preview(admin, id, config)["legacyCalls"])
            assertThrows(ResponseStatusException::class.java) { rules.preview(service, id, config) }
            assertThrows(ResponseStatusException::class.java) { rules.preview(admin, id, config.copy(endpoints = listOf("C"))) }
            val now = java.time.Instant.now()
            fun call(request: String) = pg.mapper.createObjectNode().put("service", "gateway").put("event", "gateway_request_finished")
                .put("timestamp", now.minusSeconds(5).toString()).put("requestId", request).put("attemptId", "last")
                .put("api", "chat/completions").put("teamId", team.toString()).put("publicModel", "studio").put("endpointId", "A")
            val events = listOf(call("legacy"), call("legacy").put("event", "gateway_route_selected").put("attemptId", "first"),
                call("named").put("businessId", "support"), call("outside").put("teamId", UUID.randomUUID().toString()),
                call("other-api").put("api", "messages"), call("other-model").put("publicModel", "other"),
                call("old").put("timestamp", now.minusSeconds(90000).toString()), call("unknown").putNull("endpointId"))
            history.store(events, externalTrace = true)
            history.store(events, externalTrace = true)
            fun preview(pool: BusinessPoolConfig) = pg.mapper.valueToTree<tools.jackson.databind.JsonNode>(rules.preview(admin, id, pool))
            val first = preview(config)
            val samples = first.path("samples")
            assertEquals(3, samples.size())
            assertEquals(id.toString(), samples[0].path("after").path("poolId").asString())
            assertFalse(samples[1].path("after").path("allowed").asBoolean())
            assertEquals("publication", samples[2].path("before").path("scope").asString())
            assertEquals(listOf("A", "B"), samples[2].path("before").path("endpoints").values().map { it.asString() })
            assertFalse(samples[2].path("after").path("allowed").asBoolean())
            assertTrue(first.path("platformDefaultLost").asBoolean())
            assertEquals(1L, first.path("legacyCalls").asLong())
            assertEquals(1L, first.path("newlyDeniedCalls").asLong())
            assertEquals(1L, first.path("unknownCalls").asLong())
            assertEquals(1L, preview(config.copy(teamId = null, groupId = "enterprise")).path("legacyCalls").asLong())
            assertEquals(2L, preview(config.copy(teamId = null)).path("legacyCalls").asLong())
            assertTrue(rules.list(admin).isEmpty())

            val defaultId = UUID.randomUUID()
            rules.save(admin, defaultId, config.copy(teamId = null, groupId = "enterprise", businessId = null, endpoints = listOf("A")))
            rules.save(admin, id, config.copy(businessId = "unconfigured-1"))
            val edit = preview(config)
            assertEquals(0L, edit.path("newlyDeniedCalls").asLong())
            val editedRows = edit.path("samples")
            assertEquals(listOf("A"), editedRows[0].path("after").path("endpoints").values().map { it.asString() })
            assertNotEquals("unconfigured-1", editedRows[1].path("businessId").asString())
            assertEquals("group", editedRows[2].path("after").path("scope").asString())
            assertEquals("unconfigured-1", rules.list(admin).single { it.id() == id }.businessId())
            val replacement = config.copy(teamId = null, groupId = "enterprise")
            assertEquals(1L, rules.preview(admin, defaultId, replacement)["newlyDeniedCalls"])
            // Moving the group default into a team that already has coverage would look harmless there.
            val otherTeam = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'second')", otherTeam)
            val otherPool = config.copy(teamId = otherTeam)
            rules.save(admin, UUID.randomUUID(), otherPool.copy(businessId = null))
            val moved = rules.preview(admin, defaultId, otherPool)
            assertEquals(false, moved["platformDefaultLost"])
            assertEquals(0L, moved["newlyDeniedCalls"])
            val lost = moved["previousDefaultLost"] as Map<*, *>
            assertEquals("enterprise", lost["groupId"])
            assertEquals(1L, lost["newlyDeniedCalls"])
            val aliases = CatalogAdminController(CatalogTokens(adminToken, serviceToken), CatalogAdministration(CatalogDatabase(pg.db, pg.tx)))
            aliases.publication(admin, "second-studio", CatalogPublication("kimi-k3", listOf(PublishedEndpoint("A"))))
            val newModel = otherPool.copy(publicModel = "second-studio", businessId = null, endpoints = listOf("A"))
            val movedModel = rules.preview(admin, defaultId, newModel)["previousDefaultLost"] as Map<*, *>
            assertEquals("studio", movedModel["publicModel"])
            assertEquals(1L, movedModel["newlyDeniedCalls"])
            assertNull(rules.list(admin).single { it.id() == defaultId }.businessId())
        }
    }

    @Test fun `preview uses exact Gemini actions and distinguishes missing evidence from an idle protocol`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            setup(pg)
            val service = pg.businessPoolService()
            val protocols = arrayOf(api, "google-gemini", "dashscope-video", "openai-embeddings")
            pg.db.update("UPDATE catalog_endpoint SET protocols=?,approved_protocols=? WHERE id='A'", protocols, protocols)
            pg.db.update("UPDATE catalog_publication SET api_endpoints='{}' WHERE public_model='studio'")
            val id = UUID.randomUUID()
            val config = BusinessPoolConfig("studio", api, listOf("A"), teamId = team)
            service.save(false, id, config)
            service.save(false, UUID.randomUUID(), config.copy(businessId = "support"))
            val group = config.copy(teamId = null, groupId = "enterprise", endpoints = listOf("B"))
            assertEquals(true, service.preview(false, UUID.randomUUID(), group)["teamOverrideLost"])
            fun preview(protocol: String) = service.preview(false, id, config.copy(api = protocol))
            assertEquals(0L, preview("openai-embeddings")["legacyCalls"])
            val now = java.time.Instant.now().minusSeconds(3).toString()
            fun call(name: String, path: String) = pg.mapper.createObjectNode().put("service", "gateway").put("event", "gateway_request_finished")
                .put("timestamp", now).put("requestId", name).put("attemptId", "attempt").put("api", path)
                .put("teamId", team.toString()).put("publicModel", "studio").put("endpointId", "A")
            pg.requestHistory().store(listOf(
                call("generate", "gemini/generateContent"), call("stream", "gemini/streamGenerateContent"),
                call("count", "gemini/countTokens"), call("different", "gemini/countTokens-extra"),
                call("named", "gemini/generateContent").put("businessId", "support"),
                call("media", "dashscope-video").putNull("publicModel"),
                call("embedding", "openai-embeddings").putNull("endpointId"),
            ), externalTrace = true)
            val gemini = preview("google-gemini")
            assertEquals(3L, gemini["legacyCalls"])
            assertEquals(api, (gemini["previousDefaultLost"] as Map<*, *>)["api"])
            for (protocol in listOf("dashscope-video", "openai-embeddings")) {
                val result = preview(protocol)
                assertEquals(1L, result["unknownCalls"])
                assertNull(result["legacyCalls"])
                assertNull(result["newlyDeniedCalls"])
            }
        }
    }

    @Test fun `late stream evidence cannot replace a newer winner or a revised key`() {
        PostgresFixture.open().use { pg ->
            setup(pg)
            val at = java.time.Instant.parse("2025-01-01T00:00:00Z")
            fun remember(endpoint: String, seconds: Long, owner: UUID = team) =
                pg.db.confirmAffinity(key, "studio", api, endpoint, 1, "support", owner, at.plusSeconds(seconds))
            fun winner() = pg.db.queryForObject("SELECT endpoint FROM account_affinity WHERE key_id=? AND NOT deleted", String::class.java, key)
            remember("B", 20)
            remember("A", 10)
            remember("A", 20)
            remember("A", 30, UUID.randomUUID())
            assertEquals("B", winner())
            remember("A", 40)
            assertEquals("A", winner())
            pg.db.update("UPDATE account_api_key SET revision=revision+1 WHERE id=?", key)
            remember("B", 50)
            assertEquals("A", winner())
        }
    }
}
