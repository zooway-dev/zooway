package org.zooway.gateway.diagnostics

import org.zooway.common.config.HttpClientPools
import org.springframework.core.env.StandardEnvironment
import org.zooway.common.config.DelegationSettings
import org.zooway.common.delegation.DiagnosticCall
import org.zooway.common.delegation.ProbeTarget
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.GatewaySettings
import java.net.URI
import java.time.Duration
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import reactor.netty.http.server.HttpServer

internal class DiagnosticTransportTest {
    @Test fun `loopback admission accepts local explanations and keeps provider data out of page errors`() {
        fun rejection(body: String): ResponseStatusException {
            val response = ClientResponse.create(HttpStatus.BAD_REQUEST)
                .header("Content-Type", "application/json").header("X-Private", "private-header-example").body(body).build()
            return assertThrows(ResponseStatusException::class.java) { readDiagnosticResult(response).block() }
        }
        val model = rejection("""{"error":{"message":"Expected a model string","headers":{"X-Private":"private-example"}}}""")
        assertEquals(400, model.statusCode.value())
        assertEquals("请在诊断请求中提供字符串类型的 model。", model.reason)
        assertEquals("请核对诊断团队的模型授权。", rejection("""{"message":"Model is unavailable to this team"}""").reason)
        for (body in listOf("""{"error":{"message":"Expected a model string: Bearer private-example"}}""",
                """{"error":{"message":{"secret":"private-example"}}}""", """{"message":"private-header-example"}""",
                """{"message":broken""", "")) {
            assertEquals("诊断请求未通过准入校验，请核对请求字段、所选协议和诊断团队的预付限制。", rejection(body).reason)
        }
        val plain = ClientResponse.create(HttpStatus.PAYMENT_REQUIRED).header("Content-Type", "text/plain")
            .body("private-header-example").build()
        val payment = assertThrows(ResponseStatusException::class.java) { readDiagnosticResult(plain).block() }
        assertEquals(402, payment.statusCode.value())
        assertEquals("请检查诊断团队的余额、预算和预付配置。", payment.reason)
    }

    @Test fun `a completed probe verdict retains its status and fields even on an HTTP error`() {
        val response = ClientResponse.create(HttpStatus.BAD_REQUEST).header("Content-Type", "application/json")
            .body("""{"httpStatus":400,"verdict":{"supported":false}}""").build()
        val result = readDiagnosticResult(response).block()!!
        assertEquals(400, result.path("httpStatus").asInt())
        assertFalse(result.path("verdict").path("supported").asBoolean())
    }

    @Test fun `short metadata budget applies to plan and prepare while actual model execution gets its own deadline`() {
        val server = HttpServer.create().host("127.0.0.1").port(0).handle { request, response ->
            request.receive().then(Mono.defer {
                if (request.uri() == "/internal/provider-diagnostics")
                    Mono.delay(Duration.ofMillis(900)).then(response.header("Content-Type","application/json").sendString(Mono.just("{\"ok\":true}")).then())
                else Mono.never<Void>()
            })
        }.bindNow()
        val pools = HttpClientPools(StandardEnvironment())
        try {
            val gateway = GatewaySettings("remote", URI("http://127.0.0.1:${server.port()}"), Duration.ofSeconds(10),
                diagnosticMetadataTimeout=Duration.ofMillis(500))
            val transport = DiagnosticTransport(null, null, pools, gateway, DelegationSettings("fixture", 1024, 1024))
            val ref = AttemptRef("req", "attempt")
            val call = DiagnosticCall("ep","openai-chat","model",false,true)
            val deadline = System.currentTimeMillis()+10_000
            assertTrue(transport.execute(call, ref, deadline).block(Duration.ofSeconds(8))!!.path("ok").asBoolean())
            for (action in listOf(transport.prepare(call, ref, deadline), transport.plan(ProbeTarget("ep","openai-chat"), ref, deadline))) {
                assertEquals(504, assertThrows(ResponseStatusException::class.java) { action.block(Duration.ofSeconds(3)) }.statusCode.value())
            }
        } finally { pools.close(); server.disposeNow() }
    }
}
