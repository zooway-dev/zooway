package org.zooway.gateway.routing

import org.zooway.common.access.CustomerRates
import org.zooway.common.billing.WalletReservation
import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.gateway.billing.PrepaidQuoteKey
import org.zooway.gateway.chat.ChatRequestBody
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.customerrate.estimateChatTpm
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class BailianRouteTest {
    @Test fun mixedSnapshotKeepsPublishedOrderLimitsAndPrimaryModelBinding() {
        val chat = "openai-chat"
        val ids = listOf("main", "backup")
        val endpoints = ids.map { RuntimeCatalog.Endpoint(it, it, it, it, null, setOf(chat), null, emptyMap(),
            null, null, true, emptySet(), setOf(chat), "passed", "", emptyMap(), 8192L, emptyMap()) }
        val mixed = RuntimeCatalog.MixedRoute(ids.reversed(), 32768L, 4096L)
        val publication = RuntimeCatalog.Publication("alias", "main", ids, emptyMap(), mapOf(chat to emptyList()), mapOf(chat to mixed))
        val catalog = RuntimeCatalog(20, emptyList(), endpoints, listOf(publication), emptyList(),
            RuntimeCatalog.ChatFailover(setOf(503), emptyMap()))
        val mapper = JsonMapper.shared()
        val snapshot = mapper.readValue(mapper.writeValueAsBytes(catalog), RuntimeCatalog::class.java)
        val models = GatewayModels(GatewaySettings("remote", URI("http://127.0.0.1"), Duration.ofSeconds(2)))
        models.prepare(snapshot)()
        val route = models.byName.getValue("alias")
        assertEquals(20L, route.catalogRevision)
        assertEquals(ids.reversed(), route.candidates(chat))
        assertEquals(mixed, route.mixedRoutes[chat])
        assertEquals(setOf("main"), route.primaryEndpoints)
    }

    @Test fun flashAuthorizationFollowsCandidatesAcrossRetries() {
        val api = ChatApi.CHAT_COMPLETIONS
        val chat = setOf(api.profile)
        val settings = GatewaySettings("remote", URI("http://127.0.0.1"), Duration.ofSeconds(2))
        val models = GatewayModels(settings)
        val team = UUID.randomUUID()
        for ((model, provider, maximum) in listOf(Triple("qwen3.8-flash", "bailian.second", 131072L),
                Triple("deepseek-flash", "deepseek-official", 393216L))) {
            val default = if (model == "deepseek-flash") 8192L else 16384L
            val ids = listOf("A", "B")
            val endpoints = ids.map { id -> RuntimeCatalog.Endpoint(id, if (id == "B") "bailian-beijing" else provider, model,
                if (id == "B" && model == "deepseek-flash") "deepseek-v4.1-flash" else model, null, chat, null, emptyMap(), null, null, true,
                emptySet(), chat, "passed", "", emptyMap(), maximum, emptyMap()) }
            val publication = RuntimeCatalog.Publication("alias", model, ids, emptyMap())
            models.prepare(RuntimeCatalog(1, emptyList(), endpoints, listOf(publication), emptyList(),
                RuntimeCatalog.ChatFailover(emptySet(), emptyMap())))()
            val route = models.byName.getValue("alias")
            assertEquals(default, route.defaultOutput)
            val bounds = List(2) { CustomerRates.Bound(1000000, maximum) }
            fun admission(extra: String, candidates: List<String>, expected: Long): PrepaidQuoteKey {
                val bytes = """{"model":"alias","messages":[{"role":"user","content":"hi"}]$extra}""".toByteArray()
                val body = ChatRequestBody.scan(bytes, JsonMapper.shared(), api)
                val limit = body.requestedMaxOutputTokens ?: route.defaultOutput
                assertEquals(expected, limit)
                val req = WalletReservation.Request(team, "test", body.model, api.profile, candidates, Instant.EPOCH,
                    "gateway", null, limit, body.inputBytes(0))
                val cost = bytes.size + 128L + minOf(maximum, expected)
                assertEquals(cost, estimateChatTpm(req, bounds, false))
                assertEquals(2 * cost, estimateChatTpm(req, bounds, true))
                return PrepaidQuoteKey(req)
            }
            val order = route.candidates(api.profile)
            val key = admission("", order, default)
            assertEquals(key, admission("", order.reversed(), default))
            assertNotEquals(key.copy(bodyBytes = null), admission(""","max_tokens":32000""", order, 32000L).copy(bodyBytes = null))
            admission(""","max_completion_tokens":${maximum + 1}""", order, maximum + 1)
        }
    }

    @Test fun regionalSwitchesKeepIndependentRoutesForTheSameModel() {
        val ids = listOf("bailian-beijing", "bailian.second", "bailian-compat")
        val chat = setOf("openai-chat")
        val endpoints = ids.map { RuntimeCatalog.Endpoint(it, it, "model", null, null, chat, null, emptyMap(),
            null, null, true, emptySet(), chat, "passed", "", emptyMap(), null, emptyMap()) }
        val publication = RuntimeCatalog.Publication("model", "model", ids, emptyMap())
        val catalog = RuntimeCatalog(1, emptyList(), endpoints, listOf(publication), emptyList(),
            RuntimeCatalog.ChatFailover(emptySet(), emptyMap()))
        fun candidates(enabled: Boolean, overrides: Map<String, Boolean> = emptyMap()): List<String> {
            val settings = GatewaySettings("remote", URI("http://127.0.0.1"), Duration.ofSeconds(2),
                providerEnabled = overrides, bailianEnabled = enabled)
            val models = GatewayModels(settings)
            models.prepare(catalog)()
            return models.byName.getValue("model").candidates("openai-chat")
        }
        assertEquals(ids, candidates(true))
        assertEquals(ids.drop(1), candidates(true, mapOf("bailian-beijing" to false)))
        assertEquals(listOf("bailian-compat"), candidates(false))
    }
}
