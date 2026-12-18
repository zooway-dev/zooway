package org.zooway.control.alerts

import org.zooway.common.id.UuidV7
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.http.missing
import java.math.BigDecimal
import java.net.URI
import org.springframework.stereotype.Service

@Service
internal class AlertManagementService(
    private val repo: AlertRepo,
    private val history: AlertHistoryQuery,
    private val client: AlertWebhookClient,
) {
    private val kinds = setOf("feishu","wecom","dingtalk","webhook")

    fun overview(): Map<String,Any> {
        val events = history.history()
        return mapOf("channels" to history.list(),"rules" to history.rules(),"history" to events)
    }

    fun save(input: AlertChannelInput): Map<String,String> {
        val id = input.id?.let { label(it,128) } ?: UuidV7.create().toString()
        val name = label(input.name,256)
        if (input.kind !in kinds) badInput("Unknown alert channel type")
        // Editing a name with the masked target returned by GET must preserve the original credential.
        if (input.target.endsWith("/••••")) {
            if (repo.updateMasked(id, name, input) == 0) badInput("No saved target matches this channel")
            return mapOf("id" to id)
        }
        val uri = runCatching { URI(label(input.target,4096)) }.getOrNull()
        if (uri == null || uri.scheme !in setOf("http","https") || uri.host == null || uri.userInfo != null || uri.fragment != null)
            badInput("Expected an HTTP(S) webhook URL")
        repo.save(id, name, input, client.encrypt(id, uri), "${uri.scheme}://${uri.rawAuthority}/••••")
        return mapOf("id" to id)
    }

    fun update(id: String,input: AlertRuleInput) {
        if (id !in alertMetrics) missing()
        if ((id.startsWith("rule-provider-") || id in setOf("rule-batch-timeout","rule-media-timeout")) && (input.limit?.signum() ?: 0) != 0)
            badInput("Event alerts trigger on transition and have no threshold")
        if (input.channelIds.size > 32 || input.channelIds.distinct().size != input.channelIds.size ||
            input.severity !in setOf("info","warn","danger") || (input.limit?.abs() ?: BigDecimal.ZERO) > BigDecimal("1e12") ||
            (id != "rule-margin" && (input.limit?.signum() ?: 0) < 0) ||
            (input.secondaryLimit != null && input.secondaryLimit.compareTo(BigDecimal.ONE.negate()) != 0 &&
                (id != "rule-netty" || input.secondaryLimit.signum()<0))) badInput("Invalid alert rule")
        val ids = input.channelIds.toTypedArray()
        if (history.channelCount(ids) != ids.size) badInput("Unknown alert channel")
        repo.updateRule(id, input, ids)
    }
}
