package org.zooway.protocol.catalog

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.credentials.CredentialKeyring
import org.zooway.common.credentials.SealedCredential

/** Decoded only on catalog refresh. Routes retain the key of their own immutable revision. */
internal class ManagedCatalogKeys(catalog: RuntimeCatalog, load: () -> CredentialKeyring = CredentialKeyring::fromEnvironment) {
    internal class Key(private val value: String?, val issue: String?) {
        fun token(): String = requireNotNull(value) { requireNotNull(issue) }
    }

    private val versions = run {
        val ring = runCatching(load)
        catalog.credentialKeyChecks().mapValues { (version, check) -> ring.mapCatching { it.verify(version, check) } }
    }
    private val providers = catalog.providers().mapNotNull { provider ->
        provider.managedCredential()?.let { provider.id() to open("provider", provider.id(), it) }
    }.toMap()
    private val endpoints = catalog.endpoints().mapNotNull { endpoint ->
        endpoint.managedCredential()?.let { endpoint.id() to open("endpoint", endpoint.id(), it) }
    }.toMap()
    val issue: String? = providers.values.firstNotNullOfOrNull { it.issue } ?: endpoints.values.firstNotNullOfOrNull { it.issue }

    fun forProvider(id: String): Key? = providers[id]

    fun forEndpoint(row: RuntimeCatalog.Endpoint): Key? = endpoints[row.id()]
        ?: if (row.apiKeyEnv() == null) providers[row.providerId()] else null

    private fun open(kind: String, id: String, sealed: SealedCredential): Key = try {
        val verified = requireNotNull(versions[sealed.version()]) { "Missing registered fingerprint for managed credential version" }
        val token = verified.getOrThrow().open(kind, id, sealed)
        require(token.isNotEmpty() && token.all { it.code in 33..126 }) { "Managed API key is not a valid HTTP credential" }
        Key(token, null)
    } catch (invalid: IllegalArgumentException) {
        Key(null, invalid.message ?: "Managed credential unavailable")
    }
}
