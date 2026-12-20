package org.zooway.control.directory.connector

import org.zooway.control.directory.MAX_DIRECTORY_ENTRIES
import org.zooway.control.http.badInput
import org.zooway.control.http.validationMessage
import tools.jackson.databind.JsonNode

internal val cloudDirectoryKinds = setOf("feishu","dingtalk","wecom")
internal data class CloudDirectoryConfig(val appId: String, val rootDepartmentId: String, val mappedDepartmentIds: Set<String>? = null,
    val agentId: String = "", val readDismissions: Boolean = false)

internal fun cloudDirectoryConfig(kind: String, config: JsonNode): CloudDirectoryConfig {
    val appField = if (kind == "wecom") "corpId" else "appId"
    val keys = mutableSetOf(appField,"rootDepartmentId","mappedDepartmentIds")
    if (kind == "wecom") keys.add("agentId")
    if (kind == "dingtalk") keys.add("readDismissions")
    if (!config.isObject || config.propertyNames().any { it !in keys }) badInput("Unknown cloud directory setting.")
    fun value(key: String): String? = config[key]?.let {
        if (!it.isString || !cloudId(it.stringValue())) badInput(validationMessage("field.directoryId", key))
        it.stringValue()
    }
    val app = value(appField) ?: badInput("Configure the directory application or corporate ID.")
    val root = value("rootDepartmentId") ?: if (kind == "feishu") "0" else "1"
    val agent = if (kind == "wecom") value("agentId") ?: badInput("Configure the WeCom agentId.") else ""
    if (kind == "wecom" && !positiveDecimal(agent)) badInput("WeCom agentId must be a positive numeric ID.")
    fun validDepartment(id: String) = if (kind == "feishu") feishuDepartmentId(id) else positiveDecimal(id)
    if (!(kind == "feishu" && root == "0") && !validDepartment(root)) badInput("Invalid root department ID.")
    val mapping = config["mappedDepartmentIds"]
    val selected = when {
        mapping == null || mapping.isString && mapping.stringValue() == "all" -> null
        mapping.isArray && mapping.size() <= MAX_DIRECTORY_ENTRIES -> mapping.values().map {
            if (!it.isString || !validDepartment(it.stringValue())) badInput("Invalid mapped department ID.")
            it.stringValue()
        }.toSet().also { if (it.size != mapping.size()) badInput("Duplicate mapped department ID.") }
        else -> badInput("Supply all or a bounded list of stable department IDs.")
    }
    val hr = config["readDismissions"]?.let {
        if (!it.isBoolean) badInput("readDismissions must be a boolean.")
        it.booleanValue()
    } ?: false
    return CloudDirectoryConfig(app,root,selected,agent,hr)
}

private fun positiveDecimal(id: String) = id.isNotEmpty() && id.all { it in '0'..'9' } &&
    id.first() != '0' && id.toLongOrNull() != null
internal fun feishuDepartmentId(id: String) = id.startsWith("od-") && id.length in 4..64 && cloudId(id)
private fun cloudId(id: String) = id.length in 1..256 && id.all {
    it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._-"
} && id != "." && id != ".."
