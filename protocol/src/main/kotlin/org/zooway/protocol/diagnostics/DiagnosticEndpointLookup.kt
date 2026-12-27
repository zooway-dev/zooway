package org.zooway.protocol.diagnostics

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.delegation.ProviderDiscoveryTarget
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import org.zooway.protocol.llm.ChatRoute

/** A probe must report the same revision that supplied its route. */
internal interface DiagnosticEndpointLookup {
    fun presetCredentials(): Map<String, Boolean>
    fun diagnostic(id: String, api: ChatApi): Pair<Long, ChatRoute>?
    fun diagnosticMedia(id: String, api: String): Pair<Long, UpstreamEndpoint>?
    fun diagnosticTransport(provider: String): ProviderTransportFactory
    fun systemPrompt(versions: String?): String?
    fun cachedDiscovery(target: ProviderDiscoveryTarget): UpstreamEndpoint?
    fun discovery(target: ProviderDiscoveryTarget, catalog: RuntimeCatalog): UpstreamEndpoint
}
