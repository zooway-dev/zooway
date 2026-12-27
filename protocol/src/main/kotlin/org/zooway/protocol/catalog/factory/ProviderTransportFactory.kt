package org.zooway.protocol.catalog.factory

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.protocol.catalog.ProviderProtocol
import org.zooway.protocol.catalog.ProviderSettings
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.llm.conversion.ProviderConversationFormat
import org.zooway.protocol.llm.transport.ChatWire
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI

/** Builds catalog transports and describes their diagnostics. A disabled provider must not fall back to generic HTTP. */
internal interface ProviderTransportFactory {
    val providerId: String
    val staticProxy: UpstreamProxy? get() = null
    val manualModelDiscovery: Boolean get() = false
    val probeToolChoiceSeparately: Boolean get() = false
    val conversation: ProviderConversation? get() = null

    fun probeRegion(host: String): String? = null
    /** A catalog-selected transport must never be inferred from an arbitrary operator-chosen provider ID. */
    val catalogMode: String? get() = null
    fun matches(id: String): Boolean = catalogMode == null && id == providerId
    fun catalogSettings(id: String, origin: URI, auth: RuntimeCatalog.ProviderAuth): ProviderSettings = error("Unknown catalog transport")
    fun identities(host: String): List<String> = emptyList()
    fun installed(catalog: RuntimeCatalog) {}
    fun settings(id: String, origin: URI?, configured: ProviderSettings?): ProviderSettings? =
        configured ?: origin?.let {
            val protocols = ChatApi.entries.filter { api -> api != ChatApi.SYSTEM_ONE }.map { api -> ProviderProtocol(api.profile) }
            ProviderSettings(id, it, protocols)
        }

    fun validateInference(api: String) {}
    fun wire(id: String, api: ChatApi, auth: UpstreamAuth): ChatWire? = null

    object Default : ProviderTransportFactory {
        override val providerId = ""
    }
}

/** A conversion-only wire can reuse an existing chat client without being advertised as that client's native API. */
internal class ProviderConversation(
    val protocol: String,
    val client: ChatApi,
    val wire: ChatWire,
    val format: ProviderConversationFormat,
    val validate: (auth: UpstreamAuth, hasCustomRequest: Boolean) -> Unit,
)
