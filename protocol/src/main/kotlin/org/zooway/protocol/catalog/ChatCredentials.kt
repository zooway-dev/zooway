package org.zooway.protocol.catalog

import org.zooway.common.credentials.CredentialKeyring
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import org.springframework.stereotype.Component

@Component
internal class ChatCredentials(providers: List<UpstreamAuthProvider>) {
    private val byMethod = buildMap {
        for (provider in providers + StaticKeyAuth) for (method in provider.methods) {
            require(put(method, provider) == null) { "Duplicate upstream authentication provider for $method" }
        }
    }

    fun provider(auth: UpstreamAuth): UpstreamAuthProvider =
        requireNotNull(byMethod[auth]) { "Missing upstream authentication provider for $auth" }

    fun validate(auth: UpstreamAuth, reference: String?, url: URI, trustedBase: URI, proxy: UpstreamProxy): String {
        val provider = provider(auth)
        val name = reference ?: provider.defaultReference ?: error("Missing provider credential reference")
        require(!CredentialKeyring.isReservedReference(name)) { "Reserved credential reference" }
        provider.validate(name, url, trustedBase, proxy)
        return name
    }
}
