package org.zooway.protocol.transport

import org.zooway.common.catalog.RuntimeCatalog
import reactor.netty.http.client.HttpClient
import reactor.netty.transport.ProxyProvider

internal fun RuntimeCatalog.Proxy.toProxy() = UpstreamProxy(UpstreamProxy.Type.valueOf(type().uppercase()),
    host()?.takeIf(String::isNotBlank), port(), usernameEnv()?.takeIf(String::isNotBlank), passwordEnv()?.takeIf(String::isNotBlank))

data class UpstreamProxy(
    val type: Type = Type.DIRECT,
    val host: String? = null,
    val port: Int? = null,
    val usernameEnv: String? = null,
    val passwordEnv: String? = null,
) {
    enum class Type { DIRECT, HTTP, SOCKS5 }

    init {
        if (type == Type.DIRECT) {
            require(host == null && port == null && usernameEnv == null && passwordEnv == null) {
                "A direct connection takes no proxy address or credentials"
            }
        } else {
            require(!host.isNullOrBlank() && host.none { it.isWhitespace() || it in "/@?#\\" } && port != null && port in 1..65535) {
                "A proxy needs a hostname and a port from 1 to 65535"
            }
            require((usernameEnv == null && passwordEnv == null) || (!usernameEnv.isNullOrBlank() && !passwordEnv.isNullOrBlank())) {
                "Configure proxy username-env and password-env together"
            }
        }
    }

    internal fun hasCredentials() = listOfNotNull(usernameEnv, passwordEnv).all { !upstreamEnvironment(it).isNullOrEmpty() }

    internal fun configure(client: HttpClient): HttpClient {
        if (type == Type.DIRECT) return client
        val username = usernameEnv?.let(::credential)
        val password = passwordEnv?.let(::credential)
        val proxyType = if (type == Type.HTTP) ProxyProvider.Proxy.HTTP else ProxyProvider.Proxy.SOCKS5
        return client.proxy { spec ->
            val proxy = spec.type(proxyType).host(requireNotNull(host)).port(requireNotNull(port))
            if (username != null && password != null) proxy.username(username).password { password }
        }
    }

    private fun credential(name: String): String = upstreamEnvironment(name)?.takeIf(String::isNotEmpty)
        ?: error("Proxy credential environment variable '$name' is missing or empty")
}
