package org.zooway.control.turnstile

import org.zooway.common.i18n.uiText
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.config.SystemPolicy
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.credentials.StoredCredential
import org.zooway.control.http.badInput
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

@Component
internal class TurnstileManager(private val config: SystemConfigRepo, private val keys: ManagedCredentials,
                               private val audit: OperatorAuditRepo) {
    fun read(): Turnstile = read(lock = false)

    private fun read(lock: Boolean): Turnstile {
        val value = config.policy(SystemPolicy.TURNSTILE, lock)
        val credential = value.required("secretVersion").asString().takeIf(String::isNotEmpty)?.let {
            StoredCredential(it, value.required("secretCiphertext").asString(), value.required("secretMask").asString(),
                value.required("secretKeyCheck").asString())
        }
        return Turnstile(value.required("enabled").booleanValue(), value.required("siteKey").asString(),
            value.required("protectSignup").booleanValue(), value.required("protectPasswordReset").booleanValue(),
            value.required("protectCheckin").booleanValue(), value.required("allowedHostnames").filter { it.isString }.map { it.asString() },
            credential)
    }

    @Transactional
    fun save(input: TurnstileInput): Turnstile {
        val old = read(lock = true)
        if (input.clearSecretKey == true && input.secretKey != null) badInput(uiText("turnstile.conflict"))
        val secret = when {
            input.clearSecretKey == true -> null
            input.secretKey != null -> keys.seal(TURNSTILE_CREDENTIAL_SCOPE, "1", input.secretKey)
            else -> old.secret
        }
        val siteKey = input.siteKey ?: old.siteKey
        if (siteKey.length > 256 || siteKey.any { it.code !in 33..126 }) badInput(uiText("turnstile.key"))
        val hosts = input.allowedHostnames?.let {
            if (it.size > 64) badInput(uiText("turnstile.max"))
            it.map(::turnstileHost).distinct()
        } ?: old.hostnames
        val value = Turnstile(input.enabled ?: old.enabled, siteKey, input.protectSignup ?: old.protectSignup,
            input.protectPasswordReset ?: old.protectPasswordReset, input.protectCheckin ?: old.protectCheckin, hosts, secret)
        if (value.enabled && (siteKey.isEmpty() || secret == null)) badInput(uiText("turnstile.required"))
        config.savePolicy(SystemPolicy.TURNSTILE, mapOf("enabled" to value.enabled, "siteKey" to siteKey,
            "protectSignup" to value.protectSignup, "protectPasswordReset" to value.protectPasswordReset,
            "protectCheckin" to value.protectCheckin, "allowedHostnames" to hosts, "secretVersion" to secret?.version.orEmpty(),
            "secretCiphertext" to secret?.ciphertext.orEmpty(), "secretMask" to secret?.mask.orEmpty(),
            "secretKeyCheck" to secret?.keyCheck.orEmpty()))
        audit.change("settings.turnstile_updated", "turnstile_settings", "1",
            mapOf("enabled" to value.enabled, "secretKeyConfigured" to (secret != null)))
        return value
    }
}
