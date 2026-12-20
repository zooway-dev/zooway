package org.zooway.control.accounts.idp

import org.zooway.control.http.validationMessage
import org.zooway.common.i18n.uiText
import com.fasterxml.jackson.annotation.JsonAnySetter
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.teams.TeamEligibilityQuery
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.unauthorized
import java.util.UUID
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Service
internal class ProviderLoginService(
    private val providers: IdentityProviderQuery,
    private val repo: IdentityProviderRepo,
    private val changes: IdentityProviderManager,
    private val teams: TeamEligibilityQuery,
    private val endpoints: IdentityEndpoints,
    private val credentials: ManagedCredentials? = null
) {
    class Settings(val secretEnv: String? = null, val jitProvision: Boolean? = null,
                   val defaultTeamId: UUID? = null, val config: JsonNode? = null,
                   @param:com.fasterxml.jackson.annotation.JsonProperty(access=com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
                   val clientSecret: String? = null, val clearClientSecret: Boolean? = null) {
        @JsonAnySetter fun unknown(@Suppress("UNUSED_PARAMETER") name: String, @Suppress("UNUSED_PARAMETER") value: JsonNode?) {
            badInput("Unknown identity provider setting.")
        }
    }

    fun discover(audience: String): List<Map<String,Any?>> {
        if (audience != "admin" && audience != "portal") return emptyList()
        return providers.discoverProviders(admin = audience == "admin")
    }

    fun active(id: String, audience: String, kind: String): LoginProvider =
        providers.provider(id)?.takeIf { it.kind == kind && it.allows(audience) } ?: unauthorized(LOGIN_METHOD_UNAVAILABLE)

    fun forSecurity(actor: OperatorIdentity, id: String): LoginProvider =
        providers.forSecurity(actor, id) { it }

    fun describe(actor: OperatorIdentity, id: String): Map<String, Any> =
        providers.forSecurity(actor, id) { p ->
            mapOf("id" to p.id, "name" to p.name, "kind" to p.kind, "preset" to p.preset, "enabled" to p.enabled,
                "portalEnabled" to p.portalEnabled, "adminEnabled" to p.adminEnabled, "secretEnv" to p.secretEnv,
                "credentialMode" to when { p.stored != null -> "managed"; p.secretEnv.isNotEmpty() -> "environment"; else -> "none" },
                "credentialVersion" to p.stored?.version.orEmpty(), "clientSecretMask" to p.stored?.mask.orEmpty(),
                "jitProvision" to p.jitProvision, "defaultTeamId" to p.defaultTeamId, "config" to p.config)
        }

    fun configure(actor: OperatorIdentity, id: String, input: Settings) =
        changes.configure(actor, id) { provider ->
            saveSettings(id, provider, input)
        }

    private fun saveSettings(id: String, p: LoginProvider, input: Settings) {
        val clear = input.clearClientSecret == true
        if (input.clientSecret != null && (clear || !input.secretEnv.isNullOrEmpty()))
            badInput(uiText("auth.credentialChoice"))
        if (input.clientSecret != null && p.kind == "ldap") badInput(uiText("auth.ldapSecret"))
        val secret = if (input.clientSecret != null) "" else input.secretEnv ?: p.secretEnv
        checkSecretReference(secret)
        val stored = when {
            input.clientSecret != null -> requireNotNull(credentials).seal(IDENTITY_PROVIDER_CREDENTIAL,id,input.clientSecret)
            clear || secret.isNotEmpty() -> null
            else -> p.stored
        }
        val keys = when (p.kind) {
            "oidc" -> setOf("issuer","clientId") + CALLBACK_KEYS
            "ldap" -> LDAP_KEYS
            "oauth2" -> {
                when (p.preset) {
                    "github" -> setOf("clientId","portalRedirectUris")
                    "linuxdo" -> setOf("clientId","portalRedirectUris","minTrustLevel")
                    "wecom" -> corporateIdentityFields.getValue(p.preset) + CALLBACK_KEYS + "agentId"
                    else -> (corporateIdentityFields[p.preset] ?: badInput("Choose a supported OAuth2 preset.")) + CALLBACK_KEYS
                }
            }
            else -> badInput("Unsupported identity provider kind.")
        }
        val config = JsonMapper.shared().createObjectNode().setAll(p.config as tools.jackson.databind.node.ObjectNode)
        input.config?.let { update ->
            if (!update.isObject) badInput("Provider config must be an object.")
            for ((key,value) in update.properties()) {
                if (key !in keys) badInput("Unsupported provider setting. Supply credentials through secretEnv.")
                if (!value.isNull) config.set(key,value)
            }
        }
        val identity = when (p.kind) {
            "ldap" -> {
                if (secret.isEmpty()) badInput("A service bind credential reference is required.")
                val directory = ldapDirectory(config,endpoints)
                config.put("loginAttribute",directory.login)
                config.put("subjectAttribute",directory.subject)
                setOf("url","baseDn","subjectAttribute")
            }
            "oidc" -> {
                val issuer = endpoints.https(field(config,"issuer"))
                if (issuer.rawQuery != null) badInput("OIDC issuer cannot have a query.")
                field(config,"clientId",256)
                validateRedirects(config)
                setOf("issuer")
            }
            else -> {
                if (secret.isEmpty() && stored == null && !(clear && !p.config.isEmpty))
                    badInput(uiText("auth.requiredSecret"))
                validateRedirects(config,corporate=true)
                if (p.social) {
                    val clientId = field(config,"clientId",256)
                    if (clientId.any { it == ':' || it.isWhitespace() }) badInput("Invalid OAuth2 client ID.")
                    config.get("minTrustLevel")?.let {
                        if (!it.isIntegralNumber || !it.canConvertToInt() || it.intValue() !in 0..4)
                            badInput(uiText("auth.minimumTrust"))
                    }
                    setOf("clientId")
                } else {
                    validateCorporate(config,p.preset)
                    corporateIdentityFields.getValue(p.preset)
                }
            }
        }
        if (p.config.size() > 0 && identity.any { p.config.get(it) != config.get(it) })
            conflict("Register a new provider ID to change the identity authority.")
        val team = input.defaultTeamId ?: p.defaultTeamId.takeIf(String::isNotEmpty)?.let(UUID::fromString) ?: NO_TEAM
        if (team != NO_TEAM && !teams.externalDefaultTeamAvailable(team))
            badInput("Choose an existing default team.")
        val jit = input.jitProvision ?: p.jitProvision
        if (jit && team != NO_TEAM && id == "manual") badInput("Use a distinct provider ID for JIT membership.")
        repo.saveProviderLogin(id, secret, stored, jit, team, config.toString())
    }

    private fun validateCorporate(config: JsonNode, preset: String) {
        val appField = if (preset == "wecom") "corpId" else "appId"
        for (key in corporateIdentityFields.getValue(preset)) {
            if (key != appField && !config.has(key)) continue
            val id = field(config,key,256)
            if (id == "." || id == ".." || id.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it !in "_.-" })
                badInput(validationMessage("field.corporateId", key))
        }
        if (preset == "wecom") {
            val agent = field(config,"agentId",32)
            if (agent.first() == '0' || agent.any { it !in '0'..'9' } || agent.toLongOrNull() == null)
                badInput("WeCom agentId must be a positive numeric ID.")
        }
    }

    private fun validateRedirects(config: JsonNode, corporate: Boolean = false) {
        var count = 0
        for (key in CALLBACK_KEYS) {
            val list = config.get(key) ?: continue
            if (!list.isArray || list.size() > 8) badInput("Use up to eight callback URIs per audience.")
            for (item in list) {
                if (!item.isString) badInput("Invalid callback URI.")
                val uri = absoluteIdentityUri(item.asString())
                if (uri.scheme != "https" || uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || corporate && '*' in uri.path)
                    badInput("Register an exact HTTPS callback page.")
                count++
            }
        }
        if (count == 0) badInput("Register a callback URI for an enabled audience.")
    }

    private fun field(config: JsonNode, key: String, max: Int = 2048): String =
        config.get(key)?.takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() && it.length <= max && it.none(Char::isISOControl) }
            ?: badInput(validationMessage("field.providerSetting", key))

    companion object {
        private val NO_TEAM = UUID(0,0)
        private val CALLBACK_KEYS = setOf("portalRedirectUris","adminRedirectUris")
        private val LDAP_KEYS = setOf("url","baseDn","bindDn","loginAttribute","subjectAttribute")
    }
}
