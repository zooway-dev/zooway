package org.zooway.gateway.diagnostics

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.zooway.common.billing.BillingMode
import org.zooway.common.config.HttpClientPools
import org.zooway.common.delegation.TrialTarget
import org.zooway.common.i18n.UiLanguage
import org.zooway.common.routing.ChannelRouting
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.routing.ChannelAdmission
import org.zooway.gateway.routing.RouteControl
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.env.StandardEnvironment
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import reactor.core.publisher.Mono

internal class ModelTrialTest {
    private val mapper = JsonMapper.shared()
    private val target = TrialTarget("selected", "supplier", "model", "openai-chat", 7, false, false,
        ChannelRouting.Target("route", "key"))

    @Test fun firstTrialRefreshesAValidButOlderViewAndStillHonorsCooldownAndRevision() {
        val views = AtomicInteger()
        val requests = AtomicInteger()
        fun view(routes: Map<String, ChannelRouting.Target>, states: Map<String, ChannelRouting.State> = emptyMap()) =
            mapper.writeValueAsBytes(ChannelRouting.View(routes, states, 3, 10_000L, 60_000L))
        val current = AtomicReference(view(emptyMap()))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { request ->
            request.use {
                requests.incrementAndGet()
                if (it.requestMethod == "GET" && it.requestURI.path == "/internal/routing/view") views.incrementAndGet()
                val bytes = current.get()
                it.responseHeaders.set("Content-Type", "application/json")
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        val pools = HttpClientPools(StandardEnvironment())
        try {
            val settings = GatewayAccountSettings(URI("http://127.0.0.1:" + server.address.port), "placeholder")
            val channels = ChannelAdmission(RouteControl(pools, settings))
            channels.synchronize().block()
            current.set(view(mapOf(target.endpointId to target.channel)))
            val version = AtomicInteger(6)
            val syncs = AtomicInteger()
            awaitTrialReady(target, channels, UiLanguage.EN, { requested ->
                Mono.fromRunnable {
                    syncs.incrementAndGet()
                    version.set(requested.toInt())
                }
            }) { version.get().toLong() }.block()
            assertEquals(1, syncs.get())
            assertEquals(7, version.get())
            assertEquals(2, views.get())
            assertEquals(target.channel, channels.admit(target.endpointId, System.currentTimeMillis() + 1000).block()?.target)

            val rotated = target.copy(channel = ChannelRouting.Target("new", "rotated"))
            val cooling = ChannelRouting.State(1, System.currentTimeMillis() + 30_000, 0, "CREDENTIAL")
            current.set(view(mapOf(rotated.endpointId to rotated.channel), mapOf("rotated" to cooling)))
            fun reject(selection: TrialTarget, version: Long) = assertThrows(ResponseStatusException::class.java) {
                awaitTrialReady(selection, channels, UiLanguage.EN, { Mono.empty() }) { version }.block()
            }
            assertEquals(409, reject(rotated, 8).statusCode.value())
            val failed = assertThrows(ResponseStatusException::class.java) {
                awaitTrialReady(target, channels, UiLanguage.EN, { Mono.error(IllegalStateException()) }) { 6 }.block()
            }
            assertEquals(412, failed.statusCode.value())
            assertEquals(2, views.get())
            val denied = reject(rotated, 7)
            assertEquals(412, denied.statusCode.value())
            assertEquals(UiLanguage.EN.text("trial.cooling"), denied.reason)
            assertEquals(UiLanguage.EN.text("trial.sync"), reject(target, 7).reason)
            assertEquals(4, views.get())
            assertEquals(views.get(), requests.get()) // No claim, probe or model POST during readiness.
        } finally {
            pools.close()
            server.stop(0)
        }
    }

    @Test fun onlyTheSelectedRevisionIsAccepted() {
        val input = mapper.createObjectNode().put("expectedRevision", "9007199254740993")
        assertEquals(9007199254740993L, trialRevision(input, UiLanguage.ZH_CN))
        assertEquals(0L, trialRevision(input.put("expectedRevision", 0), UiLanguage.EN))
        for (invalid in listOf(input.deepCopy().put("stream", true), input.deepCopy().put("prompt", "another"),
            input.deepCopy().put("expectedRevision", -1), input.deepCopy().put("expectedRevision", 1.5),
            input.deepCopy().put("expectedRevision", "9223372036854775808"), mapper.createObjectNode())) {
            val error = assertThrows(ResponseStatusException::class.java) { trialRevision(invalid, UiLanguage.EN) }
            assertEquals(400, error.statusCode.value())
        }
    }

    @Test fun onlyAVisibleReplyFromTheAuthorizedEndpointCanFinishTheFirstStep() {
        val raw = mapper.createObjectNode().put("ok", true).put("endpointId", "selected").put("providerId", "supplier")
            .put("reply", "Hello").put("requestId", "trial-child").put("durationMs", 31)
            .put("bodyText", "diagnostic details").put("outboundHeaders", "private")
        raw.putObject("usage").put("promptTokens", 0L).put("completionTokens", 1L)
        val safe = trialResult(raw, target, UiLanguage.EN)
        assertEquals("Hello", safe.path("reply").asString())
        assertEquals(0L, safe.at("/usage/promptTokens").longValue())
        assertFalse(safe.has("bodyText"))
        assertFalse(safe.has("outboundHeaders"))
        assertFalse(safe.has("endpointId"))
        if (BillingMode.current == BillingMode.FULL) {
            assertEquals("missing_price", safe.path("costStatus").asString())
            assertEquals("pending", trialResult(raw, target.copy(purchaseConfigured = true), UiLanguage.EN).path("costStatus").asString())
        }
        raw.withObjectProperty("usage").put("promptTokens", -1)
        assertFalse(trialResult(raw, target, UiLanguage.EN).has("usage"))
        for (invalid in listOf(raw.deepCopy().put("reply", "  "), raw.deepCopy().put("ok", false),
            raw.deepCopy().put("providerId", "fallback"), raw.deepCopy().put("endpointId", "fallback"))) {
            val error = assertThrows(ResponseStatusException::class.java) { trialResult(invalid, target, UiLanguage.ZH_CN) }
            assertEquals(502, error.statusCode.value())
        }
    }
}
