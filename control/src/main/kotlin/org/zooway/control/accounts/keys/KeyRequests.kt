package org.zooway.control.accounts.keys

import org.zooway.control.http.validationMessage
import com.fasterxml.jackson.annotation.JsonAnySetter
import org.zooway.control.http.badInput
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

internal class IssuedKey(val id: UUID, val apiKey: String)

internal data class KeyRequest(val teamId: UUID, val name: String, val retryEnabled: Boolean? = null, val affinityEnabled: Boolean? = null,
                      val expiresAt: Instant? = null, val allowedModels: Set<String>? = null, val rpmLimit: Int? = null,
                      val budgetPeriod: String? = null, val budgetLimit: BigDecimal? = null, val budgetCurrency: String? = null,
                      val allowProtocolConversion: Boolean? = null, val tpmLimit: Long? = null, val allowedIps: Set<String>? = null,
                      val keyTag: String? = null) {
    // Issuing a usable key after silently dropping a requested restriction grants too much access.
    @JsonAnySetter
    fun unsupported(name: String, @Suppress("UNUSED_PARAMETER") value: tools.jackson.databind.JsonNode?) {
        badInput(validationMessage("field.keyOption", name))
    }
}

internal data class KeyGuardrails(val expiresAt: Instant? = null, val allowedModels: Set<String>? = null, val rpmLimit: Int? = null,
                      val budgetPeriod: String? = null, val budgetLimit: BigDecimal? = null, val budgetCurrency: String? = null,
                      val tpmLimit: Long? = null, val allowedIps: Set<String>? = null, val neverExpires: Boolean? = null) {
    @JsonAnySetter
    fun unsupported(name: String, @Suppress("UNUSED_PARAMETER") value: tools.jackson.databind.JsonNode?) {
        badInput(validationMessage("field.keyOption", name))
    }
}

internal data class KeyRetryPolicy(val retryEnabled: Boolean, val affinityEnabled: Boolean = false) {
    fun validate() { if (affinityEnabled && !retryEnabled) badInput("Affinity requires ordered retry") }
}
