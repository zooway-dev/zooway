package org.zooway.protocol.provider.azure

import org.zooway.common.catalog.AzureBinding
import java.util.UUID
import org.springframework.boot.context.properties.ConfigurationProperties

/** Deployment-owned. Only (exact public host, alias) is selectable in the operator console. */
@ConfigurationProperties("protocol.azure")
class AzureSettings(val identities: List<Identity> = emptyList()) {
    class Identity(
        val host: String,
        val alias: String,
        val type: Type,
        val tenantId: String = "",
        val clientId: String = "",
        val secretEnv: String = "",
    ) {
        init {
            require(AzureBinding.validHost(host) && AzureBinding.validName(alias)) { "Invalid Azure resource or identity alias" }
            if (type == Type.APPLICATION) {
                require(guid(tenantId) && guid(clientId) && secretEnv.startsWith("ZOOWAY_AZURE_SECRET_") &&
                    secretEnv.length in 21..128 && secretEnv.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }) {
                    "An Azure application needs tenant/client UUIDs and a dedicated secret environment reference"
                }
            } else require(tenantId.isEmpty() && secretEnv.isEmpty() && (clientId.isEmpty() || guid(clientId))) {
                "An Azure VM managed identity takes only an optional client UUID"
            }
        }

        private fun guid(value: String) = value.length == 36 && runCatching { UUID.fromString(value).toString().equals(value, true) }.getOrDefault(false)
    }

    enum class Type { APPLICATION, MANAGED }

    private val byHost = identities.associateBy { it.host to it.alias }
    init { require(byHost.size == identities.size) { "Duplicate Azure alias for resource" } }

    internal fun identity(host: String, alias: String): Identity =
        requireNotNull(byHost[host to alias]) { "Azure identity is unavailable for this resource on this Protocol" }
}
