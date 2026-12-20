package org.zooway.gateway.access

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.BusinessPool
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.gateway.routing.PublicModel
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

internal class BusinessPoolsTest {
    private val team = UUID.randomUUID()
    private val member = AccessSnapshot.Client(UUID.randomUUID(), UUID.randomUUID(), team, true, true, 1, "enterprise")
    private val api = "openai-chat"

    private fun rule(vararg endpoints: String, teamId: UUID? = null, group: String? = null, business: String? = null) =
        BusinessPool(UUID.randomUUID(), teamId, group, "m", api, business, endpoints.toList())

    @Test fun `business selection uses authenticated identity and cannot broaden either default pool`() {
        val pools = BusinessPools(listOf(
            rule("public"), rule("A", "B", "C", group = "enterprise"), rule("B", "A", teamId = team),
            rule("B", "A", "C", "public", business = "support", teamId = team),
            rule("C", business = "offline", teamId = team),
        ))
        assertEquals(listOf("B", "A"), pools.select("m", api, member, null)!!.endpoints)
        assertEquals(listOf("B", "A"), pools.select("m", api, member, "support")!!.endpoints)
        assertTrue(pools.select("m", api, member, "offline")!!.endpoints.isEmpty())
        assertTrue(pools.select("m", api, member, "unknown")!!.endpoints.isEmpty())
        val outsider = AccessSnapshot.Client(UUID.randomUUID(), member.userId(), UUID.randomUUID(), false, false, 1, null)
        assertEquals(listOf("public"), pools.select("m", api, outsider, null)!!.endpoints)
        assertTrue(pools.select("m", api, outsider, "support")!!.endpoints.isEmpty())
        assertNull(pools.select("other", api, outsider, null))
        assertTrue(pools.select("other", api, outsider, "support")!!.endpoints.isEmpty())
    }

    @Test fun `a business order retains only the currently published and locally routable endpoints`() {
        val pool = rule("C", "B", "A", business = "batch", teamId = team)
        val selected = BusinessPools(listOf(pool)).select("m", api, member, "batch")
        val model = PublicModel("m", mapOf(api to listOf("A", "B")), RuntimeCatalog.ChatFailover(emptySet(), emptyMap()))
        val grant = ModelAccess(member, mapOf(api to setOf("A", "C")), pool = selected)
        assertEquals(listOf("A"), grant.candidates(model, api))
        assertTrue(BusinessPools(listOf(pool)).select("m", api, member, null)!!.endpoints.isEmpty())
    }

    @Test fun `a publication switch denies disjoint snapshots without claiming the API is missing`() {
        val failover = RuntimeCatalog.ChatFailover(emptySet(), emptyMap())
        fun routes(id: String) = PublicModel("m", mapOf(api to listOf(id)), failover)
        fun access(id: String) = ModelAccess(member, mapOf(api to setOf(id)))
        for ((old, next) in listOf("A" to "B", "B" to "A")) {
            val switched = access(next)
            assertTrue(switched.candidates(routes(old), api).isEmpty())
            val error = assertThrows(ResponseStatusException::class.java) { switched.requireChatCandidates(routes(old), api) }
            assertEquals(503, error.statusCode.value())
            assertEquals(listOf(next), switched.requireChatCandidates(routes(next), api))
        }
        val nativeAndBridge = PublicModel("m", mapOf(api to listOf("A", "B")), failover, mapOf(api to listOf("A")))
        val denied = BusinessPools(listOf(rule("A", teamId = team))).select("m", api, member, "unknown")
        val blocked = listOf(ModelAccess(member, emptyMap()), access("B"), access("B").copy(pool = denied))
        for (grant in blocked) {
            val error = assertThrows(ResponseStatusException::class.java) { grant.requireChatCandidates(nativeAndBridge, api, nativeOnly = true) }
            assertEquals(404, error.statusCode.value())
        }
    }

    @Test fun `a business pool cannot opt a key into conversion or expand a native-only operation`() {
        val pool = BusinessPools(listOf(rule("bridge", "native", teamId = team))).select("m", api, member, null)
        val model = PublicModel("m", mapOf(api to listOf("bridge", "native")), RuntimeCatalog.ChatFailover(emptySet(), emptyMap()),
            mapOf(api to listOf("native")))
        val grant = mapOf(api to setOf("bridge", "native"))
        val optedIn = AccessSnapshot.Client(member.keyId(), member.userId(), team, true, true, 1, "enterprise", null, emptySet(), null, true)
        assertEquals(listOf("native"), ModelAccess(member, grant, pool = pool).candidates(model, api))
        val allowed = ModelAccess(optedIn, grant, pool = pool)
        assertEquals(listOf("bridge", "native"), allowed.candidates(model, api))
        assertEquals(listOf("native"), allowed.candidates(model, api, nativeOnly = true))
    }

    @Test fun `a snapshot key without an explicit conversion grant remains usable on native routes`() {
        val mapper = JsonMapper.builder().build()
        val row = mapper.valueToTree<tools.jackson.databind.node.ObjectNode>(member)
        row.remove("allowProtocolConversion")
        assertFalse(mapper.treeToValue(row, AccessSnapshot.Client::class.java).allowProtocolConversion())
        row.putNull("allowProtocolConversion")
        assertFalse(mapper.treeToValue(row, AccessSnapshot.Client::class.java).allowProtocolConversion())
    }

    @Test fun `business header accepts one bounded ASCII id`() {
        val headers = HttpHeaders()
        assertNull(headers.businessId())
        headers.add(BusinessPool.HEADER, "app-7.prod_1")
        assertEquals("app-7.prod_1", headers.businessId())
        headers.add(BusinessPool.HEADER, "other")
        assertThrows(ResponseStatusException::class.java) { headers.businessId() }
        for (invalid in listOf("", "svc,ops", "svc ", "a".repeat(129), "客户")) {
            headers.set(BusinessPool.HEADER, invalid)
            assertThrows(ResponseStatusException::class.java) { headers.businessId() }
        }
    }
}
