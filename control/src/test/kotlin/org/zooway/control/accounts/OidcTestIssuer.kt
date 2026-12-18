package org.zooway.control.accounts

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.login.AuthorizationStart
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import tools.jackson.databind.json.JsonMapper

internal class OidcTestIssuer(temp: Path, port: Int = 0, private val clientSecret: String? = null) : AutoCloseable {
    private val mapper = JsonMapper.shared()
    private val tls = localTls(temp)
    private val server = HttpsServer.create(InetSocketAddress("127.0.0.1", port), 0)
    private val origin = "https://127.0.0.1:" + server.address.port
    val issuer = origin + "/realm"
    val discovery = mapOf("issuer" to issuer, "authorization_endpoint" to (origin + "/authorize"),
        "token_endpoint" to (origin + "/token"), "jwks_uri" to (origin + "/keys"),
        "code_challenge_methods_supported" to listOf("S256"),
        "token_endpoint_auth_methods_supported" to listOf(if (clientSecret == null) "none" else "client_secret_basic"))
    @Volatile var discoveryBody: String = mapper.writeValueAsString(discovery)
    @Volatile var tokenErrorBody: String? = null
    private val signing = RSAKeyGenerator(2048).keyID("server").generate()
    private val codes = ConcurrentHashMap<String, Map<String, String>>()
    val exchanges = AtomicInteger()
    val network = IdentityNetworkClient(StandardEnvironment().apply {
        propertySources.addFirst(MapPropertySource("test-issuer", mapOf("ZOOWAY_IDP_ALLOWED_ORIGINS" to origin,
            "ZOOWAY_IDP_PRIVATE_ADDRESSES" to "127.0.0.1")))
    }, tls)

    init {
        server.httpsConfigurator = HttpsConfigurator(tls)
        server.createContext("/realm/.well-known/openid-configuration") { send(it, discoveryBody) }
        server.createContext("/authorize") { exchange ->
            val auth = params(exchange.requestURI.rawQuery.orEmpty())
            if (exchange.requestMethod != "GET" || auth["client_id"] != "client" || auth["response_type"] != "code" ||
                auth["code_challenge_method"] != "S256" || auth["state"].isNullOrEmpty() || auth["nonce"].isNullOrEmpty())
                return@createContext send(exchange, "{}", 400)
            val code = issue(auth)
            send(exchange, mapper.writeValueAsString(mapOf("code" to code, "state" to auth.getValue("state"))))
        }
        server.createContext("/keys") { send(it, JWKSet(signing.toPublicJWK()).toString()) }
        server.createContext("/token") { exchange ->
            exchanges.incrementAndGet()
            tokenErrorBody?.let { return@createContext send(exchange, it, 400) }
            val form = params(exchange.requestBody.reader(Charsets.UTF_8).readText())
            val auth = codes.remove(form["code"]) ?: return@createContext send(exchange, "{}", 400)
            val pause = temp.resolve("pause-exchange")
            if (Files.exists(pause)) {
                Files.writeString(temp.resolve("exchange-started"), "ready")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (Files.exists(pause) && System.nanoTime() < deadline) Thread.sleep(10)
            }
            val verifier = form["code_verifier"].orEmpty()
            val hash = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            if (!authenticatedClient(exchange.requestHeaders.getFirst("Authorization"),form)) return@createContext send(exchange, "{}", 401)
            if (form["grant_type"] != "authorization_code" || form["redirect_uri"] != auth["redirect_uri"] ||
                Base64.getUrlEncoder().withoutPadding().encodeToString(hash) != auth["code_challenge"])
                return@createContext send(exchange, "{}", 400)
            val now = Instant.now()
            val claims = JWTClaimsSet.Builder().issuer(issuer).subject("subject").audience("client")
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(120))).claim("nonce", auth["nonce"])
                .claim("preferred_username", "worker").claim("email", "verified@example.test").claim("email_verified", true)
                .claim("name", "Example").build()
            val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signing.keyID).build(), claims)
            jwt.sign(RSASSASigner(signing))
            send(exchange, mapper.writeValueAsString(mapOf("id_token" to jwt.serialize())))
        }
        server.start()
    }

    private fun authenticatedClient(header: String?, form: Map<String,String>): Boolean {
        if ("client_secret" in form) return false
        if (clientSecret == null) return header == null && form["client_id"] == "client"
        val credentials = "client:" + URLEncoder.encode(clientSecret, Charsets.UTF_8)
        return "client_id" !in form && header == "Basic " + Base64.getEncoder().encodeToString(credentials.toByteArray(Charsets.US_ASCII))
    }

    fun issue(start: AuthorizationStart): String {
        val uri = URI(start.authorizationUrl)
        check(origin + "/authorize" == start.authorizationUrl.substringBefore('?'))
        val auth = params(uri.rawQuery)
        check(auth["code_challenge_method"] == "S256" && auth["response_type"] == "code")
        check("openid" in auth.getValue("scope").split(' ') && "code_verifier" !in auth)
        val authorized = network.getJson(uri)
        val state = authorized.path("state")
        check(state.isString && auth["state"] == state.stringValue())
        val code = authorized.path("code")
        check(code.isString)
        return code.stringValue()
    }

    private fun issue(auth: Map<String, String>): String = UUID.randomUUID().toString().also { codes[it] = auth }

    override fun close() { network.close(); server.stop(0) }

    companion object {
        const val PORTAL = "https://gateway.example.test/portal/auth/callback"
        const val ADMIN = "https://gateway.example.test/admin/auth/callback"

        @JvmStatic fun main(args: Array<String>) {
            require(args.size in 1..2) { "Usage: OidcTestIssuer <scratch-directory> [port]" }
            val directory = Files.createDirectories(Path.of(args[0]))
            val idp = OidcTestIssuer(directory, args.getOrNull(1)?.toInt() ?: 0, System.getenv("LLMGW_TEST_OIDC_SECRET"))
            Runtime.getRuntime().addShutdownHook(Thread(idp::close))
            val ready = mapOf("issuer" to idp.issuer, "origin" to idp.origin, "truststore" to "oidc-trust.p12", "clientId" to "client")
            val staged = directory.resolve("oidc-ready.tmp")
            Files.writeString(staged, JsonMapper.shared().writeValueAsString(ready))
            Files.move(staged, directory.resolve("oidc-ready.json"), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            CountDownLatch(1).await()
        }

        fun params(query: String) = query.split('&').associate { entry ->
            URLDecoder.decode(entry.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(entry.substringAfter('='), Charsets.UTF_8)
        }

        private fun send(exchange: com.sun.net.httpserver.HttpExchange, body: String, status: Int = 200) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        fun localTls(temp: Path): SSLContext {
            val storePath = Files.createTempDirectory(temp, "issuer-").resolve("issuer.p12")
            val password = UUID.randomUUID().toString()
            val bin = if (System.getProperty("os.name").startsWith("Windows")) "keytool.exe" else "keytool"
            val tool = Path.of(System.getProperty("java.home"), "bin", bin)
            val process = ProcessBuilder(tool.toString(), "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=Test Issuer", "-validity", "2", "-ext", "SAN=IP:127.0.0.1", "-keystore", storePath.toString(),
                "-storetype", "PKCS12", "-storepass", password).redirectErrorStream(true).start()
            check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "Test issuer certificate generation failed" }
            val store = KeyStore.getInstance("PKCS12")
            Files.newInputStream(storePath).use { store.load(it, password.toCharArray()) }
            val anchors = KeyStore.getInstance("PKCS12")
            anchors.load(null, null)
            anchors.setCertificateEntry("oidc-test-issuer", store.getCertificate("server"))
            Files.newOutputStream(temp.resolve("oidc-trust.p12")).use { anchors.store(it, "changeit".toCharArray()) }
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password.toCharArray()) }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
        }
    }
}
