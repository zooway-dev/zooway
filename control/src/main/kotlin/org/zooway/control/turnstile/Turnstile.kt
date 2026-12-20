package org.zooway.control.turnstile

import org.zooway.common.i18n.uiText
import org.zooway.control.credentials.StoredCredential
import org.zooway.control.http.badInput

// This namespace is part of the authenticated ciphertext and must survive storage renames.
internal const val TURNSTILE_CREDENTIAL_SCOPE = "turnstile_settings"

internal class TurnstileInput(val enabled: Boolean? = null, val siteKey: String? = null,
    val protectSignup: Boolean? = null, val protectPasswordReset: Boolean? = null, val protectCheckin: Boolean? = null,
    val allowedHostnames: List<String>? = null, val secretKey: String? = null, val clearSecretKey: Boolean? = null)

internal class Turnstile(val enabled: Boolean, val siteKey: String, val protectSignup: Boolean, val protectPasswordReset: Boolean,
                        val protectCheckin: Boolean, val hostnames: List<String>, val secret: StoredCredential?) {
    fun publicView(): Map<String, Any> = mapOf("enabled" to enabled, "siteKey" to siteKey, "protectSignup" to protectSignup,
        "protectPasswordReset" to protectPasswordReset, "protectCheckin" to protectCheckin)

    fun adminView() = publicView() + mapOf("allowedHostnames" to hostnames, "secretKeyConfigured" to (secret != null),
        "secretKeyMask" to secret?.mask.orEmpty(), "secretKeyVersion" to secret?.version.orEmpty())

    fun protects(scene: String): Boolean = enabled && when (scene) {
        "signup" -> protectSignup
        "password_reset" -> protectPasswordReset
        "checkin" -> protectCheckin
        else -> error("Unknown Turnstile scene")
    }
}

internal fun turnstileHost(raw: String): String {
    val host = raw.trim().lowercase()
    if (host.length !in 1..253 || host.split('.').any { part -> part.length !in 1..63 ||
            part.startsWith('-') || part.endsWith('-') || part.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' } })
        badInput(uiText("turnstile.domain"))
    return host
}
