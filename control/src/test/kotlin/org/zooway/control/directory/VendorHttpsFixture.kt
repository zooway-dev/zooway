package org.zooway.control.directory

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.zooway.control.accounts.OidcTestIssuer
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.directory.connector.CloudDirectoryConfig
import org.zooway.control.directory.connector.DirectoryHttpCall
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.util.UUID
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper

internal class VendorHttpsFixture(dir: Path, private val kind: String, private val config: CloudDirectoryConfig,
    handler: (HttpExchange) -> Unit) : AutoCloseable {
    private val tls = OidcTestIssuer.localTls(dir)
    private val server = HttpsServer.create(InetSocketAddress("127.0.0.1",0),0)
    val origin: URI = URI.create("https://127.0.0.1:" + server.address.port)
    val secret: String = UUID.randomUUID().toString()
    val network = IdentityNetworkClient(MockEnvironment().withProperty("ZOOWAY_IDP_ALLOWED_ORIGINS",origin.toString())
        .withProperty("ZOOWAY_IDP_PRIVATE_ADDRESSES","127.0.0.1"),tls)
    init {
        server.httpsConfigurator = HttpsConfigurator(tls)
        server.createContext("/") { exchange -> exchange.use { handler(it) } }
        server.start()
    }
    fun call(onPage: () -> Unit = {}) = DirectoryHttpCall(kind,config,secret,network,onPage,origin)
    override fun close() { network.close(); server.stop(0) }
}

internal fun respond(exchange: HttpExchange, value: Any, status: Int = 200) {
    val bytes = JsonMapper.shared().writeValueAsBytes(value)
    exchange.responseHeaders.set("Content-Type","application/json")
    exchange.sendResponseHeaders(status,bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
}
