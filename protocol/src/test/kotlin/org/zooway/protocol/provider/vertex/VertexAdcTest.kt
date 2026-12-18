package org.zooway.protocol.provider.vertex

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.zooway.protocol.transport.UpstreamProxy
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Flux
import tools.jackson.databind.json.JsonMapper

internal class VertexAdcTest {
    @TempDir lateinit var dir: Path
    private val mapper = JsonMapper.shared()
    private val proxy = UpstreamProxy()
    private val env = mutableMapOf<String, String>()
    private val calls = ConcurrentLinkedQueue<Call>()
    private lateinit var server: HttpServer
    private lateinit var adc: VertexAuth
    private lateinit var origin: String
    private var ttl = 3600
    private var status = 200
    private var googleMetadata = true
    private class Call(val path: String, val form: Map<String, String>, val auth: String?, val flavor: String?, val body: String)

    @BeforeEach fun setup() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/", ::reply)
        server.start()
        origin = "http://127.0.0.1:" + server.address.port
        env["GCE_METADATA_HOST"] = URI.create(origin).authority
        val http = WebClient.create()
        adc = VertexAuth(mapper, { http }, env::get, dir)
    }

    @AfterEach fun close() = server.stop(0)

    private fun reply(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val body = exchange.requestBody.use { it.readAllBytes().toString(Charsets.UTF_8) }
        val form = if (body.contains('=') && !body.startsWith('{')) body.split('&').associate { part ->
            part.substringBefore('=') to URLDecoder.decode(part.substringAfter('='), Charsets.UTF_8)
        } else emptyMap()
        calls.add(Call(path, form, exchange.requestHeaders.getFirst("Authorization"), exchange.requestHeaders.getFirst("Metadata-Flavor"), body))
        if (googleMetadata) exchange.responseHeaders.add("Metadata-Flavor", "Google")
        val response = when {
            status != 200 -> mapOf("error" to "DO_NOT_ECHO_CREDENTIALS")
            path.endsWith(":generateAccessToken") -> mapOf("accessToken" to "delegated", "expireTime" to Instant.now().plusSeconds(600).toString())
            else -> mapOf("access_token" to "token-" + calls.size, "token_type" to "Bearer", "expires_in" to ttl)
        }
        val bytes = mapper.writeValueAsBytes(response)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun file(name: String, data: Map<String, Any>): String {
        val path = dir.resolve(name)
        Files.createDirectories(path.parent)
        Files.write(path, mapper.writeValueAsBytes(data))
        return path.toString()
    }

    private fun user(refresh: String): Map<String, Any> = mapOf("type" to "authorized_user", "client_id" to "client",
        "client_secret" to "secret", "refresh_token" to refresh, "token_uri" to origin + "/token", "quota_project_id" to "billing-project")

    @Test fun credentialPrecedenceSingleFlightAndRenewal() {
        env["GOOGLE_APPLICATION_CREDENTIALS"] = file("preferred.json", user("chosen refresh"))
        file(".config/gcloud/application_default_credentials.json", user("well-known refresh"))
        ttl = 1
        val result = Flux.range(1, 16).flatMap { adc.accessToken("VERTEX_API_KEY", proxy) }.collectList().block()!!
        assertEquals(setOf("token-1"), result.map { it.value }.toSet())
        assertEquals(setOf("billing-project"), result.map { it.quotaProject }.toSet())
        assertEquals(mapOf("refresh_token" to "chosen refresh", "client_id" to "client", "client_secret" to "secret",
            "grant_type" to "refresh_token"), calls.single().form)
        Thread.sleep(1100)
        env.remove("GOOGLE_APPLICATION_CREDENTIALS")
        env["GOOGLE_CLOUD_QUOTA_PROJECT"] = "override-project"
        val renewed = adc.accessToken("GOOGLE_APPLICATION_CREDENTIALS", proxy).block()!!
        assertEquals("token-2", renewed.value)
        assertEquals("override-project", renewed.quotaProject)
        assertEquals("well-known refresh", calls.last().form["refresh_token"])
    }

    @Test fun serviceAccountSignsTheExchangedAssertionWithTheConfiguredRsaKey() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val key = Base64.getMimeEncoder().encodeToString(keys.private.encoded)
        env["TEAM_ADC"] = file("sa.json", mapOf("type" to "service_account", "client_email" to "runner@example.invalid",
            "private_key_id" to "test-key-id", "private_key" to "-----BEGIN PRIVATE KEY-----\n$key\n-----END PRIVATE KEY-----", "token_uri" to origin + "/token"))
        assertEquals("token-1", adc.accessToken("TEAM_ADC", proxy).block()!!.value)
        val form = calls.single().form
        assertEquals("urn:ietf:params:oauth:grant-type:jwt-bearer", form["grant_type"])
        val parts = form.getValue("assertion").split('.')
        val decoder = Base64.getUrlDecoder()
        val header = mapper.readTree(decoder.decode(parts[0]))
        assertEquals("RS256", header.path("alg").asString())
        assertEquals("test-key-id", header.path("kid").asString())
        val claims = mapper.readTree(decoder.decode(parts[1]))
        assertEquals(origin + "/token", claims.path("aud").asString())
        assertEquals("runner@example.invalid", claims.path("iss").asString())
        assertEquals("https://www.googleapis.com/auth/cloud-platform", claims.path("scope").asString())
        assertEquals(3600, claims.path("exp").asLong() - claims.path("iat").asLong())
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initVerify(keys.public)
        sig.update(parts.take(2).joinToString(".").toByteArray(Charsets.US_ASCII))
        assertTrue(sig.verify(decoder.decode(parts[2])))
    }

    @Test fun workloadFileFederatesThenImpersonatesWithItsShortLivedBearer() {
        val subject = file("projected.json", mapOf("subject" to "oidc.value"))
        val iam = "/v1/projects/-/serviceAccounts/worker@example.invalid:generateAccessToken"
        env["GOOGLE_APPLICATION_CREDENTIALS"] = file("wif.json", mapOf("type" to "external_account", "audience" to "//iam.googleapis.com/pool/provider",
            "subject_token_type" to "urn:ietf:params:oauth:token-type:jwt", "token_url" to origin + "/v1/token",
            "credential_source" to mapOf("file" to subject, "format" to mapOf("type" to "json", "subject_token_field_name" to "subject")),
            "service_account_impersonation_url" to origin + iam, "service_account_impersonation" to mapOf("token_lifetime_seconds" to 1800)))
        assertEquals("delegated", adc.accessToken("GOOGLE_APPLICATION_CREDENTIALS", proxy).block()!!.value)
        val (sts, delegated) = calls.toList()
        assertEquals("/v1/token", sts.path)
        assertEquals("oidc.value", sts.form["subject_token"])
        assertEquals("//iam.googleapis.com/pool/provider", sts.form["audience"])
        assertEquals("urn:ietf:params:oauth:grant-type:token-exchange", sts.form["grant_type"])
        assertEquals(iam, delegated.path)
        assertEquals("Bearer token-1", delegated.auth)
        val iamBody = mapper.readTree(delegated.body)
        assertEquals("1800s", iamBody.path("lifetime").asString())
        assertEquals("https://www.googleapis.com/auth/cloud-platform", iamBody.path("scope").first().asString())
    }

    @Test fun attachedIdentityAndExplicitMissingFile() {
        env["TEAM_ADC"] = dir.resolve("missing").toString()
        assertThrows(VertexAuthFailure::class.java) { adc.accessToken("TEAM_ADC", proxy).block() }
        assertTrue(calls.isEmpty())
        assertEquals("token-1", adc.accessToken("GOOGLE_APPLICATION_CREDENTIALS", proxy).block()!!.value)
        assertEquals("/computeMetadata/v1/instance/service-accounts/default/token", calls.single().path)
        assertEquals("Google", calls.single().flavor)
        assertNull(calls.single().auth)
    }

    @Test fun gcloudImpersonationPassesTheDelegateChainToIam() {
        val iam = "/v1/projects/-/serviceAccounts/target@example.invalid:generateAccessToken"
        val delegate = "projects/-/serviceAccounts/delegate@example.invalid"
        env["GOOGLE_APPLICATION_CREDENTIALS"] = file("impersonated.json", mapOf("type" to "impersonated_service_account",
            "source_credentials" to user("delegator refresh"), "service_account_impersonation_url" to origin + iam, "delegates" to listOf(delegate)))
        assertEquals("delegated", adc.accessToken("GOOGLE_APPLICATION_CREDENTIALS", proxy).block()!!.value)
        assertEquals(listOf("/token", iam), calls.map { it.path })
        assertEquals(delegate, mapper.readTree(calls.last().body).path("delegates").path(0).asString())
    }

    @Test fun invalidImpersonationDelegateRejectsTheWholeChainBeforeExchange() {
        val url = URI.create(origin)
        val iam = origin + "/v1/projects/-/serviceAccounts/target@example.invalid:generateAccessToken"
        for (bad in listOf(null, 123, false, listOf("name"), mapOf("name" to "value"))) {
            val delegates = listOf("projects/-/serviceAccounts/delegate@example.invalid", bad)
            env["TEAM_ADC"] = file("invalid-chain.json", mapOf("type" to "impersonated_service_account",
                "source_credentials" to user("unused"), "service_account_impersonation_url" to iam, "delegates" to delegates))
            val failure = assertThrows(VertexAuthFailure::class.java) { adc.validate("TEAM_ADC", url, url, proxy) }
            assertEquals(if (bad == null) "Invalid ADC delegates" else "ADC credential configuration", failure.message)
        }
        assertTrue(calls.isEmpty())
    }

    @Test fun invalidMetadataAndIssuerFailuresAreSanitized() {
        googleMetadata = false
        val meta = assertThrows(VertexAuthFailure::class.java) { adc.accessToken("GOOGLE_APPLICATION_CREDENTIALS", proxy).block() }
        assertEquals("ADC metadata HTTP 200", meta.message)
        env["TEAM_ADC"] = file("bad.json", user("private refresh"))
        status = 403
        val failed = assertThrows(VertexAuthFailure::class.java) { adc.accessToken("TEAM_ADC", proxy).block() }
        assertEquals("OAuth refresh HTTP 403", failed.message)
    }

    @Test fun vertexResourceAndBearerOrigins() {
        val google = URI.create("https://aiplatform.googleapis.com/v1/publishers/google")
        assertEquals("https://us-east1-aiplatform.googleapis.com/v1/projects/p-123/locations/us-east1/publishers/google",
            vertexProjectBase(google, "p-123", "us-east1").toString())
        val global = URI.create("https://aiplatform.googleapis.com/v1/projects/p-123/locations/global/publishers/google")
        assertEquals(global, vertexProjectBase(global, null, null))
        assertThrows(IllegalArgumentException::class.java) { vertexProjectBase(google, "wrong/project", "global") }
        assertThrows(IllegalArgumentException::class.java) { adc.validate("VERTEX_API_KEY", URI.create("https://relay.example"), google, proxy) }
        assertThrows(IllegalArgumentException::class.java) { adc.validate("VERTEX_API_KEY", URI.create("https://aiplatform.googleapis.com:7777"), google, proxy) }
        adc.validate("VERTEX_API_KEY", global, google, proxy)
        assertEquals("token-1", adc.accessToken("VERTEX_API_KEY", proxy).block()!!.value)
        assertEquals("Google", calls.single().flavor)
    }
}
