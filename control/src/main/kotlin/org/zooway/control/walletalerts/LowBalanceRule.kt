package org.zooway.control.walletalerts

import org.zooway.common.i18n.uiText
import org.zooway.control.credentials.StoredCredential
import org.zooway.control.http.badInput
import org.zooway.control.registration.signupMailbox
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import tools.jackson.databind.JsonNode

internal class LowBalanceInput(
    val enabled: Boolean? = null, val threshold: JsonNode? = null, val cooldownMinutes: Int? = null,
    val notifyEmail: Boolean? = null, val emailRecipients: List<String>? = null,
    val webhookUrl: String? = null, val clearWebhook: Boolean = false,
) {
    fun checkedThreshold(): BigDecimal? {
        val node = threshold?.takeUnless { it.isNull } ?: return null
        val text = node.takeIf { it.isString }?.stringValue().orEmpty()
        if (text.length !in 1..67 || text.any { it !in '0'..'9' && it != '.' })
            badInput(uiText("balance.threshold"))
        return text.toBigDecimalOrNull()?.takeIf { it.scale() <= 36 && it.precision() - it.scale() <= 30 }
            ?: badInput(uiText("balance.precision"))
    }

    fun recipients(): List<String>? = emailRecipients?.let {
        if (it.size > 16) badInput(uiText("balance.recipients"))
        it.map(::signupMailbox).distinct()
    }
}

internal data class LowBalanceRule(
    val team: UUID, val enabled: Boolean = false, val threshold: BigDecimal = BigDecimal.ZERO,
    val cooldown: Int = 1440, val notifyEmail: Boolean = true, val recipients: List<String> = emptyList(),
    val hook: StoredCredential? = null, val lastNotified: Instant? = null, val lastTest: Instant? = null,
    val status: String = "", val error: String = "",
) {
    fun view(): Map<String,Any?> = mapOf("teamId" to team, "enabled" to enabled, "threshold" to threshold.toPlainString(),
        "cooldownMinutes" to cooldown, "notifyEmail" to notifyEmail, "emailRecipients" to recipients,
        "webhookConfigured" to (hook != null), "webhookMask" to hook?.mask.orEmpty(), "lastNotifiedAt" to lastNotified,
        "lastTestAt" to lastTest, "lastDeliveryStatus" to status, "lastDeliveryError" to error)
}

internal data class LowBalanceDelivery(val id: UUID, val rule: LowBalanceRule, val currency: String, val available: BigDecimal)
