package org.zooway.control.accounts.access

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.BusinessPool
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class GatewayAccessService(
    private val query: GatewayAccessQuery,
    private val accounts: AccountRepo,
    private val config: SystemConfigRepo,
) {
    // Read site settings on the same repeatable-read connection as key and publication state.
    fun access(): AccessSnapshot = query.access(config::modelApiProbeKey, config::additionalKeyHeaders)

    fun batchEndpoints(team: UUID, publicModel: String) = query.batchEndpoints(team, publicModel)

    fun read(key: UUID, model: String, api: String, revision: Long, businessId: String = ""): AccessSnapshot.Preference {
        validateBusinessId(businessId)
        return query.read(key, model, api, revision, businessId)
    }

    fun remember(key: UUID, model: String, api: String, revision: Long, preference: AccessSnapshot.Preference, businessId: String = "") {
        validateBusinessId(businessId)
        val endpoint = preference.endpointId()?.takeIf(String::isNotBlank) ?: badInput("Missing endpoint")
        if (api !in setOf("openai-chat", "openai-responses", "anthropic-messages", "ark-system-one", "google-gemini")) badInput("Unknown API")
        accounts.confirmAffinity(key, model, api, endpoint, revision, businessId, preference.deliveredAt())
    }

    private fun validateBusinessId(businessId: String) {
        if (businessId.isNotEmpty() && !BusinessPool.validBusinessId(businessId)) badInput("Invalid business identifier")
    }
}
