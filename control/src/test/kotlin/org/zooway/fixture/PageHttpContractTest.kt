package org.zooway.fixture

import org.zooway.control.api.internal.observability.ControlErrorController
import org.zooway.control.api.portal.account.PageContractFixtureController
import org.zooway.control.config.PublicApiPaths
import org.zooway.control.http.ControlProblemHandler
import org.zooway.control.http.response.*
import org.zooway.control.observability.ControlTraceRegistration
import jakarta.servlet.Filter
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID

@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@Import(PublicApiPaths::class, PageContractFixtureController::class, PageResponses::class, ControlProblemHandler::class,
    FinancialResponseAdvice::class, ControlColumnResponse::class, ControlErrorController::class, ControlTraceRegistration::class)
internal class PageHttpFixture {
    @Bean fun filterFailure() = FilterRegistrationBean(Filter { request, response, chain ->
        when ((request as HttpServletRequest).requestURI) {
            "/account/contract/filter" -> error("private filter failure")
            "/account/contract/reject" -> (response as HttpServletResponse).sendError(413, "private container message")
            else -> chain.doFilter(request, response)
        }
    })
}

internal class PageHttpContractTest {
    @Test fun `real servlet keeps one trace through MVC and container errors and preserves non JSON responses`() {
        SpringApplicationBuilder(PageHttpFixture::class.java).web(WebApplicationType.SERVLET).profiles("page-contract-test")
            .run("--server.port=0", "--spring.main.banner-mode=off", "--spring.flyway.enabled=false").use { context ->
                val base = "http://127.0.0.1:" + context.environment.getRequiredProperty("local.server.port")
                val json = context.getBean(JsonMapper::class.java)
                val client = HttpClient.newHttpClient()
                fun send(path: String, method: String = "GET", id: String? = null, body: String? = null,
                         contentType: String = "application/json", accept: String = "*/*", tag: String? = null): HttpResponse<ByteArray> {
                    val req = HttpRequest.newBuilder(URI.create(base + path)).header("Accept", accept)
                    id?.let { req.header("X-Request-Id", it) }
                    tag?.let { req.header("If-None-Match", it) }
                    if (body != null) req.header("Content-Type", contentType)
                    return client.send(req.method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?:
                        HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray())
                }
                fun envelope(reply: HttpResponse<ByteArray>, code: Int): tools.jackson.databind.JsonNode {
                    val text = reply.body().decodeToString()
                    assertEquals(200, reply.statusCode(), text)
                    assertTrue(reply.headers().firstValue("Content-Type").orElse("").contains("json"), text)
                    val result = json.readTree(reply.body())
                    assertEquals(setOf("code", "data", "message"), result.propertyNames().toSet(), text)
                    assertEquals(code, result["code"].asInt(), text)
                    val id = reply.headers().firstValue("X-Request-Id").orElseThrow()
                    val message = result["message"].asString()
                    if (code == 200) assertEquals("", message) else assertTrue(result["data"].isNull && message.isNotBlank(), text)
                    if (code == 500) assertEquals("服务器内部故障，请稍后重试（请求id：${id}）。", message)
                    else assertFalse(message.contains(id), message)
                    return result
                }
                val portal = "/portal/v1/api/account/contract"
                val page = send("$portal/page", accept = "application/vnd.llmgateway.control.v1+json")
                val data = envelope(page,200)["data"]
                assertEquals(42, data["items"][0].asInt())
                assertEquals("1.5260000000000000002", data["saleAmount"].asString())
                assertEquals("\"r1\"", page.headers().firstValue("ETag").orElseThrow())
                assertTrue(page.headers().firstValue("Cache-Control").orElseThrow().contains("no-cache"))
                assertTrue(page.headers().allValues("Vary").any { it.contains("Accept") })
                assertEquals(304, send("$portal/page", tag = "\"r1\"").statusCode())
                assertTrue(envelope(send("$portal/empty", "DELETE"),200)["data"].isNull)
                assertTrue(envelope(send("$portal/nil"),200)["data"].isNull)
                assertEquals("中文", envelope(send("$portal/string"),200)["data"].asString())
                for (path in listOf("bytes","resource","stream")) assertArrayEquals(byteArrayOf(0,1,-1), send("$portal/$path").body())
                assertEquals("raw", send("$portal/text").body().decodeToString())
                assertEquals(0, send("$portal/page","HEAD").body().size)
                for (code in listOf(401,403,409,412,422,429,502,503)) envelope(send("$portal/status/$code"),code)
                for (path in listOf("/admin/no-such-page","/portal/v1/api/missing","/account/missing")) envelope(send(path),404)
                envelope(send("$portal/empty"),405)
                envelope(send("$portal/duplicate"),409)
                assertTrue(envelope(send("$portal/param"),400)["message"].asString().contains("quantity"))
                envelope(send("$portal/param?quantity=abc"),400)
                envelope(send("$portal/body","POST",body="{"),400)
                envelope(send("$portal/body","POST",body="x",contentType="text/plain"),415)
                val generated = send("$portal/bug")
                envelope(generated,500)
                assertEquals(7, UUID.fromString(generated.headers().firstValue("X-Request-Id").get()).version())
                for (incoming in listOf(null, "valid-input-123", "not a valid id")) {
                    val traced = send("$portal/trace", id=incoming)
                    val id = traced.headers().firstValue("X-Request-Id").orElseThrow()
                    assertEquals(id, envelope(traced,200)["data"].asString())
                    if (incoming == "valid-input-123") assertEquals(incoming,id) else assertEquals(7,UUID.fromString(id).version())
                }
                for (accept in listOf(MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_HTML_VALUE)) {
                    val failure = send("/account/contract/filter", id="forwarded-123", accept=accept)
                    envelope(failure,500)
                    assertEquals("forwarded-123",failure.headers().firstValue("X-Request-Id").get())
                    envelope(send("/account/contract/reject",accept=accept),413)
                }
                val internal = send("/internal/absent",accept=MediaType.APPLICATION_JSON_VALUE)
                assertEquals(404,internal.statusCode())
                assertFalse(json.readTree(internal.body()).has("code"))
            }
    }
}
