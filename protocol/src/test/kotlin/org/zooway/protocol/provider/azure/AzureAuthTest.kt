package org.zooway.protocol.provider.azure

import org.zooway.common.catalog.AzureBinding
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.transport.OutboundHeaders
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks

internal class AzureAuthTest {
    private val host = "resource.openai.azure.com"
    private val second = "other.services.ai.azure.com"
    private val tenant = "11111111-1111-1111-1111-111111111111"
    private val client = "22222222-2222-2222-2222-222222222222"
    private val application = AzureSettings.Identity(host, "sales", AzureSettings.Type.APPLICATION, tenant, client, "ZOOWAY_AZURE_SECRET_EXAMPLE")
    private val settings = AzureSettings(listOf(application, AzureSettings.Identity(second, "sales", AzureSettings.Type.MANAGED),
        AzureSettings.Identity(second, "ops", AzureSettings.Type.MANAGED, clientId = client)))

    private class TestClock : Clock() {
        var now = 1000L
        override fun instant() = Instant.ofEpochSecond(now)
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId): Clock = throw UnsupportedOperationException()
    }

    private fun endpoint(resource: String = host, alias: String = "sales", version: String = "v1") =
        UpstreamEndpoint("example", "choice", "deployment", null, URI.create("https://$resource"), alias,
            OutboundHeaders.compile("example", emptyMap(), emptyMap()), UpstreamProxy(), UpstreamAuth.AZURE_ENTRA, false,
            azure = AzureBinding(version, alias))

    private fun success(sequence: Int) = ClientResponse.create(HttpStatus.OK).header("Content-Type", "application/json")
        .body("""{"access_token":"mock-$sequence","expires_in":"100","token_type":"Bearer"}""").build()

    @Test fun concurrentRequestsShareOnlyTheirOwnExchangeAndRejectionDoesNotReplay() {
        val clock = TestClock()
        val calls = AtomicInteger()
        val first = Sinks.one<ClientResponse>()
        val service = WebClient.builder().exchangeFunction { request ->
            assertEquals("https://login.microsoftonline.com/$tenant/oauth2/v2.0/token", request.url().toString())
            val sequence = calls.incrementAndGet()
            if (sequence == 1) first.asMono() else Mono.just(success(sequence))
        }.build()
        val auth = AzureAuth(settings, service, clock) { "test-secret" }
        val route = endpoint()
        val waiters = List(48) { auth.authorize(route).toFuture() }
        assertEquals(1, calls.get())
        first.tryEmitValue(success(1))
        val original = requireNotNull(waiters.first().join())
        assertTrue(waiters.all { it.join() === original })
        clock.now = 1089
        assertTrue(auth.authorize(route).block() === original)
        clock.now = 1090
        val renewed = auth.authorize(route).block()!!
        assertEquals(2, calls.get())
        val headers = HttpHeaders()
        original.apply(headers, route.baseUrl, byteArrayOf())
        assertEquals("Bearer mock-1", headers.getFirst("Authorization"))
        original.rejected()
        assertTrue(auth.authorize(route).block() === renewed)
        renewed.rejected()
        assertEquals(2, calls.get())
        assertThrows(IllegalArgumentException::class.java) { renewed.apply(HttpHeaders(), route.baseUrl, byteArrayOf()) }
        val replacement = auth.authorize(route).block()!!
        assertEquals(3, calls.get())
        clock.now = 1200
        assertThrows(IllegalArgumentException::class.java) { replacement.apply(HttpHeaders(), route.baseUrl, byteArrayOf()) }
        val active = auth.authorize(route).block()!!
        auth.retain(RuntimeCatalog(2, emptyList(), emptyList(), emptyList(), emptyList(), null))
        assertThrows(IllegalArgumentException::class.java) { active.apply(HttpHeaders(), route.baseUrl, byteArrayOf()) }
        auth.authorize(route).block()
        assertEquals(5, calls.get())
    }

    @Test fun exactResourceAndAudienceBindVmRequestsWithoutApplicationCredentials() {
        val urls = mutableListOf<URI>()
        val service = WebClient.builder().exchangeFunction { request ->
            assertEquals("true", request.headers().getFirst("Metadata"))
            assertFalse(request.headers().containsHeader("Authorization"))
            urls.add(request.url())
            Mono.just(success(urls.size))
        }.build()
        val auth = AzureAuth(settings, service, TestClock()) { error("Managed identities must not load secrets") }
        val transport = AzureTransport(settings, auth)
        assertFalse(transport.matches("azure"))
        assertEquals(emptyList<String>(), transport.identities("wrong.openai.azure.com"))
        assertEquals(listOf("sales", "ops"), transport.identities(second))
        for (route in listOf(endpoint(second), endpoint(second, version = AzureBinding.CLASSIC), endpoint(second, "ops"))) {
            val headers = HttpHeaders()
            auth.authorize(route).block()!!.apply(headers, route.baseUrl, byteArrayOf())
            assertEquals("Bearer mock-${urls.size}", headers.getFirst("Authorization"))
            assertFalse(headers.containsHeader("api-key"))
        }
        assertEquals(3, urls.size)
        assertTrue(urls.all { it.host == "169.254.169.254" && it.path == "/metadata/identity/oauth2/token" })
        assertTrue("resource=https://ai.azure.com/" in urls[0].query && "client_id" !in urls[0].query)
        assertTrue("resource=https://cognitiveservices.azure.com/" in urls[1].query)
        assertTrue("client_id=$client" in urls[2].query)
        assertThrows(IllegalArgumentException::class.java) { auth.authorize(endpoint(host, "ops")).block() }
        assertEquals(3, urls.size)
    }

    @Test fun failedExpiryRefreshDoesNotFallBackToAnExpiredTokenOrAnotherIdentity() {
        val clock = TestClock()
        val calls = AtomicInteger()
        val service = WebClient.builder().exchangeFunction {
            if (calls.incrementAndGet() == 1) Mono.just(success(1))
            else Mono.just(ClientResponse.create(HttpStatus.FOUND).header("Location", "https://example.invalid").body("private").build())
        }.build()
        val auth = AzureAuth(settings, service, clock) { "fixture" }
        auth.authorize(endpoint()).block()
        clock.now += 120
        val failure = assertThrows(IllegalStateException::class.java) { auth.authorize(endpoint()).block() }
        assertEquals("Azure token exchange rejected", failure.message)
        assertEquals(2, calls.get())
        assertThrows(IllegalArgumentException::class.java) { AzureSettings(listOf(application, application)) }
        assertThrows(IllegalArgumentException::class.java) {
            AzureSettings.Identity(host, "sales", AzureSettings.Type.APPLICATION, tenant, client, "OTHER_SECRET")
        }
    }

    @Test fun changedDeploymentIdentityCannotReuseCacheOrSendToAnotherHost() {
        val paths = mutableListOf<String>()
        val service = WebClient.builder().exchangeFunction { exchange ->
            paths.add(exchange.url().path)
            Mono.just(success(paths.size))
        }.build()
        val changed = AzureSettings.Identity(host, "sales", AzureSettings.Type.APPLICATION, client, tenant, "ZOOWAY_AZURE_SECRET_NEW")
        val auth = AzureAuth(settings, service, TestClock()) { "example" }
        val rotated = AzureAuth(AzureSettings(listOf(changed)), service, TestClock()) { "replacement" }
        val original = auth.authorize(endpoint()).block()!!
        assertThrows(IllegalArgumentException::class.java) { original.apply(HttpHeaders(), endpoint(second).baseUrl, byteArrayOf()) }
        val new = rotated.authorize(endpoint()).block()!!
        assertEquals(listOf("/$tenant/oauth2/v2.0/token", "/$client/oauth2/v2.0/token"), paths)
        val headers = HttpHeaders()
        new.apply(headers, endpoint().baseUrl, byteArrayOf())
        assertEquals("Bearer mock-2", headers.getFirst("Authorization"))
    }
}
