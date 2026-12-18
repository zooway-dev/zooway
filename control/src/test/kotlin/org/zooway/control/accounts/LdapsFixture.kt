package org.zooway.control.accounts

import com.unboundid.ldap.listener.InMemoryDirectoryServer
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig
import com.unboundid.ldap.listener.InMemoryListenerConfig
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchEntry
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSimpleBindRequest
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor
import com.unboundid.ldap.sdk.Attribute
import com.unboundid.ldap.sdk.Entry
import com.unboundid.ldap.sdk.OperationType
import com.unboundid.ldap.sdk.SearchScope
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import tools.jackson.databind.json.JsonMapper

internal fun ldapGuid(id: UUID): ByteArray = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
    .putInt((id.mostSignificantBits ushr 32).toInt()).putShort((id.mostSignificantBits ushr 16).toShort())
    .putShort(id.mostSignificantBits.toShort()).order(ByteOrder.BIG_ENDIAN).putLong(id.leastSignificantBits).array()

/** LDAPv3 server with a real TLS listener and password binds, usable by JUnit and separate Control processes. */
internal class LdapsFixture(dir: Path, bindPassword: String, userPassword: String, port: Int = 0,
                            interceptor: InMemoryOperationInterceptor? = null) : AutoCloseable {
    val binds = AtomicInteger()
    val beforeRaceBind = AtomicReference<(() -> Unit)?>(null)
    val clientTls: SSLContext
    val directory: InMemoryDirectoryServer
    val url get() = "ldaps://localhost:" + directory.listenPort

    init {
        Files.createDirectories(dir)
        val keys = keyStore(dir)
        val trust = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("directory", keys.getCertificate("directory"))
        }
        Files.newOutputStream(dir.resolve("ldap-trust.p12")).use { trust.store(it, STORE_PASSWORD.toCharArray()) }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, STORE_PASSWORD.toCharArray()) }
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        val tls = SSLContext.getInstance("TLS").apply { init(keyManagers.keyManagers, null, null) }
        clientTls = SSLContext.getInstance("TLS").apply { init(null, trustManagers.trustManagers, null) }
        val config = InMemoryDirectoryServerConfig(BASE).apply {
            setListenerConfigs(InMemoryListenerConfig.createLDAPSConfig("directory", InetAddress.getByName("127.0.0.1"), port,
                tls.serverSocketFactory, clientTls.socketFactory))
            setSchema(null) // One listener accepts both the OpenLDAP and AD attribute sets under test.
            setGenerateOperationalAttributes(false)
            setAuthenticationRequiredOperationTypes(OperationType.SEARCH)
            addAdditionalBindCredentials(BIND_DN, bindPassword)
            interceptor?.let(::addInMemoryOperationInterceptor)
            addInMemoryOperationInterceptor(object : InMemoryOperationInterceptor() {
                override fun processSearchEntry(entry: InMemoryInterceptedSearchEntry) {
                    if (entry.request.scope == SearchScope.BASE && entry.request.baseDN == HIDDEN_BASE) entry.setSearchEntry(null)
                }

                override fun processSimpleBindRequest(request: InMemoryInterceptedSimpleBindRequest) {
                    binds.incrementAndGet()
                    if (request.request.bindDN == "cn=race,$BASE") beforeRaceBind.getAndSet(null)?.invoke()
                }
            })
        }
        directory = InMemoryDirectoryServer(config)
        directory.add(Entry(BASE, Attribute("objectClass", "top", "domain"), Attribute("dc", "example")))
        user("user", USER, userPassword, SUBJECT)
        directory.startListening()
    }

    fun user(cn: String, login: String, password: String, subject: String? = UUID.randomUUID().toString(), parent: String = BASE) {
        val entry = Entry("cn=$cn,$parent", Attribute("objectClass", "top", "person"), Attribute("cn", cn), Attribute("sn", "Staff"),
            Attribute("uid", login), Attribute("sAMAccountName", login), Attribute("userPrincipalName", "$login@example.test"),
            Attribute("mail", "staff@example.test"), Attribute("displayName", "Directory staff"), Attribute("userPassword", password))
        if (subject != null) entry.setAttribute("entryUUID", subject)
        directory.add(entry)
    }

    override fun close() = directory.shutDown(true)

    companion object {
        const val BASE = "dc=example,dc=test"
        const val HIDDEN_BASE = "ou=hidden,$BASE"
        const val BIND_DN = "cn=directory-reader,$BASE"
        const val USER = "directory-staff"
        const val SUBJECT = "b32c8bba-3840-47dd-b7b1-9e90150f68c6"
        private const val STORE_PASSWORD = "changeit" // Scratch-only store, its public certificate is exported separately.

        private fun keyStore(dir: Path): KeyStore {
            val path = dir.resolve("ldap-server.p12")
            val keytool = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "keytool.exe" else "keytool")
            val child = ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "directory", "-keyalg", "EC", "-groupname", "secp256r1",
                "-keystore", path.toString(), "-storetype", "PKCS12", "-storepass", STORE_PASSWORD,
                "-dname", "CN=localhost", "-ext", "SAN=DNS:localhost", "-validity", "2", "-noprompt")
                .redirectErrorStream(true).redirectOutput(dir.resolve("keytool.log").toFile()).start()
            try { check(child.waitFor(15, TimeUnit.SECONDS) && child.exitValue() == 0) { "LDAP fixture keytool failed" } }
            finally { if (child.isAlive) child.destroyForcibly() }
            return KeyStore.getInstance(path.toFile(), STORE_PASSWORD.toCharArray())
        }

        @JvmStatic fun main(args: Array<String>) {
            val dir = Path.of(args.first())
            val fixture = LdapsFixture(dir, requireNotNull(System.getenv("ZOOWAY_IDP_SECRET_LDAP_TEST")),
                requireNotNull(System.getenv("LLMGW_TEST_LDAP_PASSWORD")), args.getOrNull(1)?.toInt() ?: 0)
            Runtime.getRuntime().addShutdownHook(Thread { fixture.close() })
            val metadata = mapOf("url" to fixture.url, "bindDn" to BIND_DN, "baseDn" to BASE, "loginAttribute" to "uid",
                "subjectAttribute" to "entryUUID", "username" to USER, "subject" to SUBJECT, "trustStore" to "ldap-trust.p12",
                "trustStorePassword" to STORE_PASSWORD)
            val ready = dir.resolve("ldap-ready.tmp")
            Files.write(ready, JsonMapper.shared().writeValueAsBytes(metadata))
            Files.move(ready, dir.resolve("ldap-ready.json"), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            CountDownLatch(1).await()
        }
    }
}
