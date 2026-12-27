package org.zooway.control.accounts.operator

import org.zooway.common.i18n.uiText
import org.zooway.common.id.UuidV7
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import tools.jackson.databind.JsonNode

// Stable leaf and group IDs across presets. A menu choice never confers access.
private val items = setOf(
    "analytics","observability","cluster","alerts","cost","billing.bills","billing.supplier","billing.tasks",
    "catalog.publications","catalog.endpoints","catalog.models","catalog.providers","catalog.vendors","routing",
    "catalog.health","concurrency","outbound","playground","catalog.import","catalog.prepaidBatch",
    "pricing.cards","pricing.endpoints","pricing.models","pricing.groups","pricing.teams","pricing.prepaidMedia",
    "pricing.sync","accounts.teams","accounts.users","accounts.personalModels","accounts.orgImport","accounts.keyLookup",
    "billing.rechargeChannels","billing.rechargeOffers","billing.rechargeOrders","billing.referrals","billing.checkinPolicy",
    "growth","identity.providers","identity.directory","settings.operators","settings.audit","settings.site",
    "settings.mail","settings.gateway","storage"
)
private val groups = setOf("monitor","cost_center","model_access","model_governance","pricing","accounts",
    "billing_commerce","growth_ops","identity_security","system_settings","procurement_pricing","commercial_extra",
    "customers","retail","products")
private val packages = setOf("routing","contracts","growth","security","operations")
private val fields = setOf("pins","hidden","folds","packages")
private val editKeys = fields + setOf("revision","resetFields")

internal fun navigationUpdate(body: JsonNode): NavigationUpdate {
    if (!body.isObject || body.properties().any { it.key !in editKeys }) invalid()
    val revision = body.get("revision")?.takeIf { it.isString }?.stringValue()
    if (revision.isNullOrBlank() || revision.length > 36) badInput(uiText("navigation.revision"))
    val reset = body.valueOrNull("resetFields")?.ids(fields).orEmpty()
    val changes = navigationFields(body)
    if (reset.any { it in changes }) invalid()
    return NavigationUpdate(revision, changes, reset)
}

internal class NavigationUpdate(val revision: String, private val changes: Map<String, Any>, private val reset: List<String>) {
    fun apply(current: Map<String, Any>, site: Boolean): Map<String, Any> {
        if (revision != current["revision"]) changed()
        val next = current.toMutableMap()
        for (key in reset) next.remove(key)
        next.putAll(changes)
        if (site) fillDefaults(next)
        val hidden = next["hidden"] as? List<*>
        val pins = next["pins"] as? List<*>
        if (hidden != null && pins != null) next["pins"] = pins.filterNot { it in hidden }
        if (next == current) return current
        next["revision"] = UuidV7.create().toString()
        return next
    }

    fun changed(): Nothing = conflict(uiText("navigation.conflict"))
}

internal fun navigationSnapshot(node: JsonNode, site: Boolean): Map<String, Any> {
    val result = navigationFields(node)
    if (site) fillDefaults(result)
    result["revision"] = node.get("revision")?.takeIf { it.isString }?.stringValue() ?: "0"
    return result
}

private fun fillDefaults(result: MutableMap<String, Any>) {
    result.putIfAbsent("pins", emptyList<String>())
    result.putIfAbsent("hidden", emptyList<String>())
    result.putIfAbsent("folds", emptyMap<String, Boolean>())
}

private fun navigationFields(node: JsonNode): MutableMap<String, Any> {
    val result = mutableMapOf<String, Any>()
    node.valueOrNull("pins")?.let { result["pins"] = it.ids(items) }
    node.valueOrNull("hidden")?.let { result["hidden"] = it.ids(items - "settings.site") }
    node.valueOrNull("folds")?.let { result["folds"] = it.switches(groups) }
    node.valueOrNull("packages")?.let { result["packages"] = it.switches(packages) }
    return result
}

private fun JsonNode.switches(allowed: Set<String>): Map<String, Boolean> {
    if (!isObject || size() > allowed.size) invalid()
    return properties().associate { (id, value) ->
        if (id !in allowed || !value.isBoolean) invalid()
        id to value.booleanValue()
    }
}

private fun JsonNode.valueOrNull(name: String) = get(name)?.takeUnless { it.isNull }

private fun JsonNode.ids(allowed: Set<String>): List<String> {
    if (!isArray || size() > 128) invalid()
    val ids = linkedSetOf<String>()
    for (id in this) {
        if (!id.isString || id.stringValue().length > 64 || id.stringValue() !in allowed) invalid()
        ids.add(id.stringValue())
    }
    return ids.toList()
}

private fun invalid(): Nothing = badInput(uiText("navigation.invalid"))
