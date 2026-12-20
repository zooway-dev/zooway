package org.zooway.control.accounts.idp

import org.zooway.common.i18n.uiText
import com.fasterxml.jackson.annotation.JsonAnySetter
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.label
import org.springframework.stereotype.Service

@Service
internal class IdentityProviderService(
    private val providers: IdentityProviderQuery,
    private val repo: IdentityProviderRepo,
    private val changes: IdentityProviderManager
) {
    class Metadata(val name: String? = null, val kind: String? = null, val preset: String? = null,
                   val enabled: Boolean? = null, val portalEnabled: Boolean? = null, val adminEnabled: Boolean? = null) {
        @JsonAnySetter
        fun unsupported(@Suppress("UNUSED_PARAMETER") name: String, @Suppress("UNUSED_PARAMETER") value: tools.jackson.databind.JsonNode?) {
            badInput("Only provider registration metadata is accepted.")
        }
    }

    fun list(actor: OperatorIdentity, page: Int, size: Int, q: String = ""): Map<String, Any> =
        providers.list(actor, page, size, q)

    fun save(actor: OperatorIdentity, id: String, input: Metadata) =
        changes.register(actor, id) { previous ->
            saveMetadata(id, input, previous)
        }

    private fun saveMetadata(id: String, input: Metadata, previous: Map<String, Any?>?) {
        val name = input.name?.let { label(it, 120) }
        val kind = input.kind?.also { if (it !in setOf("oidc","oauth2","ldap")) badInput("Use oidc, oauth2 or ldap.") }
        val preset = input.preset?.also { if (it.isNotEmpty()) providerId(it, 80) }
        if ((kind ?: previous?.get("kind")) == "oauth2" && (preset ?: previous?.get("preset")) in socialPresets && input.adminEnabled == true)
            badInput(uiText("auth.portalOnly"))
        if (previous == null) {
            if (kind == "oauth2" && preset !in oauthPresets) badInput("Choose a supported corporate or social OAuth2 provider.")
            val inserted = repo.registerProvider(id, name ?: badInput("Missing provider name."),
                kind ?: badInput("Missing provider kind."), preset.orEmpty(), input.enabled ?: false,
                input.portalEnabled ?: false, input.adminEnabled ?: false)
            if (inserted == 0) conflict("Provider ID is already reserved.")
        } else {
            if ((kind != null && kind != previous["kind"]) || (preset != null && preset != previous["preset"]))
                conflict("Use a new provider ID for a different identity source.")
            repo.updateProviderMetadata(id, name, input.enabled, input.portalEnabled, input.adminEnabled)
        }
    }
}
