package org.zooway.control.accounts

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.LdapLoginClient
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException

internal class IdentityNetworkTest {
    @Test fun `exact schemes hosts ports and private IPs are required and metadata stays denied even when listed`() {
        val privateIp = "10.4.3.2"
        val metadata = listOf("169.254.169.254", "100.100.100.200")
        val origins = listOf("https://issuer.example.test:444", "ldaps://$privateIp", "ldaps://10.4.3.3") + metadata.map { "https://$it" }
        val env = MockEnvironment().withProperty("ZOOWAY_IDP_ALLOWED_ORIGINS", origins.joinToString(","))
            .withProperty("ZOOWAY_IDP_PRIVATE_ADDRESSES", (listOf(privateIp) + metadata).joinToString(","))
        val network = IdentityNetworkClient(env)
        val ldap = LdapLoginClient(network.endpoints)
        try {
            assertEquals(URI("https://issuer.example.test:444/discovery"), network.endpoints.https("https://issuer.example.test:444/discovery"))
            assertEquals(listOf(privateIp), ldap.addresses(network.endpoints.ldaps("ldaps://$privateIp:636")).map { it.hostAddress })
            for (other in listOf("https://issuer.example.test", "https://issuer.example.test.invalid:444", "http://issuer.example.test:444")) {
                assertEquals(400, failure { network.endpoints.https(other) })
            }
            assertEquals(400, failure { network.endpoints.ldaps("ldaps://10.4.3.3") })
            for (address in metadata) assertEquals(400, failure { network.endpoints.https("https://$address") })
        } finally { network.close() }
    }

    @Test fun `trusted HTTPS enforces real body limits and never follows a redirect to a second approved origin`(@TempDir dir: Path) {
        val tls = OidcTestIssuer.localTls(dir)
        val source = server(tls)
        val target = server(tls)
        val origin = "https://127.0.0.1:" + source.address.port
        val other = "https://127.0.0.1:" + target.address.port
        val targetCalls = AtomicInteger()
        val limit = 256 * 1024
        val exact = ("{\"value\":\"" + "a".repeat(limit - 12) + "\"}").toByteArray()
        assertEquals(limit, exact.size)
        val announced = CountDownLatch(1)
        val release = CountDownLatch(1)
        source.createContext("/limit") { reply(it, exact, chunked = false) }
        source.createContext("/chunked") { reply(it, exact + ' '.code.toByte(), chunked = true) }
        source.createContext("/declared") { exchange ->
            exchange.use {
                it.sendResponseHeaders(200, (limit + 1).toLong())
                it.responseBody.flush()
                announced.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        source.createContext("/redirect") { exchange ->
            exchange.use { it.responseHeaders.set("Location", "$other/target"); it.sendResponseHeaders(302, -1) }
        }
        target.createContext("/target") {
            targetCalls.incrementAndGet()
            reply(it, "{}".toByteArray(), chunked = false)
        }
        val env = MockEnvironment().withProperty("ZOOWAY_IDP_ALLOWED_ORIGINS", "$origin,$other")
            .withProperty("ZOOWAY_IDP_PRIVATE_ADDRESSES", "127.0.0.1")
        val network = IdentityNetworkClient(env, tls)
        try {
            source.start()
            target.start()
            assertEquals(limit - 12, network.getJson(URI("$origin/limit")).path("value").asString().length)
            assertEquals(503, failure { network.getJson(URI("$origin/chunked")) })
            val declared = CompletableFuture.supplyAsync { failure { network.getJson(URI("$origin/declared")) } }
            try {
                assertTrue(announced.await(5, TimeUnit.SECONDS))
                assertEquals(503, declared.get(3, TimeUnit.SECONDS)) // Reject the headers before the server supplies any body.
            } finally { release.countDown() }
            network.getJson(URI("$other/target"))
            assertEquals(503, failure { network.getJson(URI("$origin/redirect")) })
            assertEquals(503, failure { network.postForm(URI("$origin/redirect"), mapOf("client_id" to "fixture"), null) })
            assertEquals(1, targetCalls.get())
        } finally {
            release.countDown()
            network.close()
            source.stop(0)
            target.stop(0)
        }
    }

    private fun server(tls: SSLContext) = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        httpsConfigurator = HttpsConfigurator(tls)
    }

    private fun reply(exchange: HttpExchange, body: ByteArray, chunked: Boolean) {
        exchange.use {
            it.responseHeaders.set("Content-Type", "application/json")
            it.sendResponseHeaders(200, if (chunked) 0 else body.size.toLong())
            it.responseBody.write(body)
        }
    }

    private fun failure(action: () -> Unit): Int = assertThrows(ResponseStatusException::class.java, action).statusCode.value()
}
