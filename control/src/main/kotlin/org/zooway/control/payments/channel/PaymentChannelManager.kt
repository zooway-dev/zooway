package org.zooway.control.payments.channel

import org.zooway.common.i18n.uiText
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.http.badInput
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

@Component
internal class PaymentChannelManager(private val repo: PaymentChannelRepo, private val keys: ManagedCredentials,
                                     private val tx: TransactionTemplate) {
    fun save(channel: String, edit: PaymentChannelInput): ChannelVersion = tx.execute {
        repo.lock(channelName(channel))
        val previous = repo.latest(channel)
        val old = previous.settings
        val supplied = mapOf("merchantKey" to edit.merchantKey, "secretKey" to edit.secretKey, "webhookSecret" to edit.webhookSecret, "apiKey" to edit.apiKey)
        val required = when (channel) {
            "epay" -> setOf("merchantKey")
            "creem" -> setOf("apiKey", "webhookSecret")
            else -> setOf("secretKey", "webhookSecret")
        }
        if (edit.testMode != null && channel != "creem") badInput(uiText("payment.creemOnly"))
        val changes = supplied.filterValues { it != null }.keys
        if (!required.containsAll(changes + edit.clearCredentials) || changes.any { it in edit.clearCredentials })
            badInput(uiText("payment.credentialConflict"))
        val credentials = old.credentials.toMutableMap()
        edit.clearCredentials.forEach(credentials::remove)
        for ((name, value) in supplied) if (value != null) {
            if (value.length !in 1..4096 || value.any { it <= ' ' || it.isISOControl() })
                badInput(uiText("payment.credential"))
            credentials[name] = keys.seal("payment_channel", "$channel:$name", value)
        }
        val current = PaymentChannel(
            edit.enabled ?: old.enabled, edit.publicBaseUrl?.let(::paymentOrigin) ?: old.publicBaseUrl,
            edit.allowedRedirectOrigins?.also { if (it.size > 32) badInput(uiText("payment.maxOrigins")) }
                ?.map(::paymentOrigin)?.distinct() ?: old.allowedRedirectOrigins,
            edit.gatewayUrl?.let(::epayGateway) ?: old.gatewayUrl, edit.pid ?: old.pid,
            edit.payTypes?.distinct() ?: old.payTypes, edit.currencies?.distinct() ?: old.currencies, credentials, edit.testMode ?: old.testMode)
        validate(channel, current, required)
        if (current == old) return@execute previous
        ChannelVersion(previous.version + 1, current).also { repo.append(channel, it.version, current) }
    }

    private fun epayGateway(value: String): String {
        if (value.isEmpty()) return ""
        val url = httpsUrl(value)
        if (url.rawQuery != null || url.rawFragment != null) badInput(uiText("payment.epayUrl"))
        val path = url.toASCIIString().trimEnd('/')
        return if (path.endsWith("/submit.php")) path else "$path/submit.php"
    }

    private fun validate(channel: String, settings: PaymentChannel, required: Set<String>) {
        if (settings.currencies.size > 20) badInput(uiText("payment.currencyCount"))
        settings.currencies.forEach(PaymentAmounts::scale)
        if (settings.pid.length > 64 || settings.pid.any { it !in '0'..'9' }) badInput(uiText("payment.pid"))
        if (settings.payTypes.size > 32 || settings.payTypes.any { it.length !in 1..32 || it.any { ch -> ch !in 'a'..'z' && ch !in '0'..'9' && ch != '_' } })
            badInput(uiText("payment.epayMethod"))
        if (channel == "epay" && settings.currencies.any { it != "CNY" }) badInput(uiText("payment.epayCny"))
        if (channel != "epay" && (settings.pid.isNotEmpty() || settings.gatewayUrl.isNotEmpty() || settings.payTypes.isNotEmpty()))
            badInput(uiText("payment.epayFields"))
        if (!settings.enabled) return
        if (settings.publicBaseUrl.isEmpty() || settings.currencies.isEmpty() || !settings.credentials.keys.containsAll(required))
            badInput(uiText("payment.required"))
        if (channel == "epay" && (settings.gatewayUrl.isEmpty() || settings.pid.isEmpty() || settings.payTypes.isEmpty()))
            badInput(uiText("payment.epayRequired"))
    }
}
