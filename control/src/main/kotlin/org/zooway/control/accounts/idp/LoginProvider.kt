package org.zooway.control.accounts.idp

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.normalizedEmail
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.credentials.StoredCredential
import org.zooway.control.http.badInput
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

internal val LOGIN_METHOD_UNAVAILABLE: String get() = uiText("auth.methodUnavailable")

// These settings identify the owner of an external subject. A WeCom agent belongs to its corporation.
internal val corporateIdentityFields = mapOf(
    "feishu" to setOf("appId","tenantKey"),
    "dingtalk" to setOf("appId","corpId"),
    "wecom" to setOf("corpId")
)

internal val socialPresets = setOf("github", "linuxdo")
internal val oauthPresets = corporateIdentityFields.keys + socialPresets

internal data class IdentityBinding(val user: UUID, val username: String, val approved: Boolean)

internal data class ExternalPrincipal(val subject: String, val username: String, val email: String = "", val displayName: String = "",
                                      val inviteCode: String? = null) {
    companion object {
        fun fromProviderProfile(subject: String, username: String, email: String?, displayName: String?): ExternalPrincipal {
            val contact = email?.takeIf { it.length <= 254 && it.none(Char::isISOControl) }?.let(::normalizedEmail)
            val name = displayName?.takeIf { it.length <= 120 && it.none(Char::isISOControl) }?.trim()
            return ExternalPrincipal(subject, username, contact.orEmpty(), name.orEmpty())
        }
    }
}

// This authenticated domain must remain stable when the provider table is renamed.
internal const val IDENTITY_PROVIDER_CREDENTIAL = "identity_provider"

internal data class LoginProvider(
    val id: String, val name: String, val kind: String, val enabled: Boolean, val portalEnabled: Boolean,
    val adminEnabled: Boolean, val jitProvision: Boolean, val defaultTeamId: String, val secretEnv: String,
    val config: JsonNode, val version: Instant, val preset: String = "", val stored: StoredCredential? = null
) {
    val social get() = kind == "oauth2" && preset in socialPresets
    val hasSecret get() = secretEnv.isNotEmpty() || stored != null

    fun allows(audience: String): Boolean {
        if (!enabled || config.isEmpty) return false
        val allowed = when (audience) {
            "portal" -> portalEnabled
            "admin" -> adminEnabled && !social
            else -> false
        }
        if (!allowed || kind != "oauth2") return allowed
        val redirects = config.path(audience + "RedirectUris")
        return preset in oauthPresets && hasSecret && redirects.isArray && !redirects.isEmpty
    }

    fun secret(managed: ManagedCredentials): String = stored?.let { managed.open(IDENTITY_PROVIDER_CREDENTIAL, id, it) } ?: secret()

    fun secret(): String {
        if (stored != null) throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, uiText("auth.credentialUnavailable"))
        if (secretEnv.isEmpty()) return ""
        checkSecretReference(secretEnv)
        return System.getenv(secretEnv)?.takeIf { it.isNotBlank() } ?: throw ResponseStatusException(
            HttpStatus.SERVICE_UNAVAILABLE, "The identity provider credential is unavailable.")
    }
}

internal fun checkSecretReference(name: String, scim: Boolean = false) {
    if (name.isEmpty()) return
    val prefix = "ZOOWAY_IDP_SECRET_"
    if (name.startsWith(prefix + "SCIM_") != scim || scim && name == prefix + "SCIM_")
        badInput("Use a dedicated credential reference for this provider type.")
    if (!name.startsWith(prefix) || name.length !in (prefix.length + 1)..128 ||
        name.drop(prefix.length).any { it !in 'A'..'Z' && it !in '0'..'9' && it != '_' })
        badInput("Use an environment variable name with prefix ZOOWAY_IDP_SECRET_.")
}

internal fun normalizedWeComSubject(value: String): String? {
    fun letterOrDigit(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
    if (value.length !in 1..64 || !letterOrDigit(value.first()) ||
        value.any { !letterOrDigit(it) && it !in "_-@." }) return null
    return value.lowercase()
}

internal fun validateExternalIdentity(subject: String, username: String) {
    if (subject.isBlank() || subject.length > 512 || subject.any(Char::isISOControl)) badInput("Invalid external subject.")
    if (username.length > 254 || username.any(Char::isISOControl)) badInput("Invalid external username.")
}

internal fun providerId(value: String, max: Int = 128) {
    if (value.length !in 1..max || value.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it !in "._-" })
        badInput("Invalid identity provider identifier.")
}
