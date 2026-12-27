package org.zooway.gateway.diagnostics

import org.zooway.common.config.DelegationSettings
import org.zooway.common.config.HttpClientPools
import org.zooway.common.delegation.DiagnosticCall
import org.zooway.common.delegation.ProbeTarget
import org.zooway.common.delegation.ProviderDiscoveryTarget
import org.zooway.common.i18n.UiLanguage
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.GatewaySettings
import java.net.URI
import java.time.Duration
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.env.StandardEnvironment
import org.springframework.http.HttpHeaders.ACCEPT_LANGUAGE
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServer

internal class DiagnosticLanguageTest {
    @Test fun `remote preparation planning discovery and execution carry the same negotiated language`() {
        val server = HttpServer.create().host("127.0.0.1").port(0).handle { request, response ->
            val header = request.requestHeaders().get(ACCEPT_LANGUAGE)
            request.receive().then(Mono.defer {
                response.header("Content-Type", "application/json").sendString(Mono.just("""{"header":"$header"}""")).then()
            })
        }.bindNow()
        val pools = HttpClientPools(StandardEnvironment())
        try {
            val settings = GatewaySettings("remote", URI("http://127.0.0.1:${server.port()}"), Duration.ofSeconds(10))
            val transport = DiagnosticTransport(null, null, pools, settings, DelegationSettings("fixture", 1024, 1024))
            val ref = AttemptRef("request", "attempt")
            val call = DiagnosticCall("ep", "openai-chat", "model", false, true)
            val deadline = System.currentTimeMillis() + 10_000
            val language = UiLanguage.from("en-GB")
            val oversized = call.copy(prompt = "x".repeat(32_769))
            val invalid = assertThrows(ResponseStatusException::class.java) {
                transport.prepare(oversized, ref, deadline, language).block(Duration.ofSeconds(5))
            }
            assertEquals(400, invalid.statusCode.value())
            assertEquals("Diagnostic prompt is too long", invalid.reason)
            val target = ProbeTarget("ep", "openai-chat")
            val requests = listOf(transport.plan(target, ref, deadline, language),
                transport.presetCredentials(ref, language),
                transport.prepare(call, ref, deadline, language),
                transport.discover(ProviderDiscoveryTarget("provider", 1), ref, deadline, language),
                transport.execute(call, ref, deadline, language))
            for (action in requests) {
                assertEquals("en", action.block(Duration.ofSeconds(5))?.path("header")?.asString())
            }
            assertEquals("zh-CN", transport.plan(target, ref, deadline).block(Duration.ofSeconds(5))?.path("header")?.asString())
        } finally {
            pools.close()
            server.disposeNow()
        }
    }

    @Test fun `loopback errors use the operator language and never expose internal details`() {
        val response = ClientResponse.create(HttpStatus.BAD_REQUEST).header("Content-Type", "application/json")
            .body("""{"error":{"message":"Expected a model string","headers":{"private":"not for the UI"}}}""").build()
        val error = assertThrows(ResponseStatusException::class.java) { readDiagnosticResult(response, UiLanguage.EN).block() }
        assertEquals(400, error.statusCode.value())
        assertEquals("Specify model as a string in the diagnostic request.", error.reason)
    }
}
