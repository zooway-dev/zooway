package org.zooway.control.payments.channel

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
        if (edit.testMode != null && channel != "creem") badInput("仅 Creem 可配置测试模式。")
        val changes = supplied.filterValues { it != null }.keys
        if (!required.containsAll(changes + edit.clearCredentials) || changes.any { it in edit.clearCredentials })
            badInput("凭据字段与渠道或清除操作冲突。")
        val credentials = old.credentials.toMutableMap()
        edit.clearCredentials.forEach(credentials::remove)
        for ((name, value) in supplied) if (value != null) {
            if (value.length !in 1..4096 || value.any { it <= ' ' || it.isISOControl() })
                badInput("支付凭据不能为空或包含空白和控制字符。")
            credentials[name] = keys.seal("payment_channel", "$channel:$name", value)
        }
        val current = PaymentChannel(
            edit.enabled ?: old.enabled, edit.publicBaseUrl?.let(::paymentOrigin) ?: old.publicBaseUrl,
            edit.allowedRedirectOrigins?.also { if (it.size > 32) badInput("最多允许 32 个跳转来源。") }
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
        if (url.rawQuery != null || url.rawFragment != null) badInput("易支付网关地址不能含查询或片段。")
        val path = url.toASCIIString().trimEnd('/')
        return if (path.endsWith("/submit.php")) path else "$path/submit.php"
    }

    private fun validate(channel: String, settings: PaymentChannel, required: Set<String>) {
        if (settings.currencies.size > 20) badInput("支付币种配置超出范围。")
        settings.currencies.forEach(PaymentAmounts::scale)
        if (settings.pid.length > 64 || settings.pid.any { it !in '0'..'9' }) badInput("易支付 pid 必须是数字商户号。")
        if (settings.payTypes.size > 32 || settings.payTypes.any { it.length !in 1..32 || it.any { ch -> ch !in 'a'..'z' && ch !in '0'..'9' && ch != '_' } })
            badInput("易支付支付方式必须是网关支持的英文标识。")
        if (channel == "epay" && settings.currencies.any { it != "CNY" }) badInput("易支付 v1 的回调金额单位为人民币元。")
        if (channel != "epay" && (settings.pid.isNotEmpty() || settings.gatewayUrl.isNotEmpty() || settings.payTypes.isNotEmpty()))
            badInput("当前渠道不可配置易支付参数。")
        if (!settings.enabled) return
        if (settings.publicBaseUrl.isEmpty() || settings.currencies.isEmpty() || !settings.credentials.keys.containsAll(required))
            badInput("启用前请配置回调基址、币种与全部渠道凭据。")
        if (channel == "epay" && (settings.gatewayUrl.isEmpty() || settings.pid.isEmpty() || settings.payTypes.isEmpty()))
            badInput("启用易支付前请配置网关、商户号和支付方式。")
    }
}
