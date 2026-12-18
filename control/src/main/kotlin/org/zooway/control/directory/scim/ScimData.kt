package org.zooway.control.directory.scim

import org.zooway.common.access.SCIM_GROUP
import org.zooway.common.access.SCIM_USER
import org.zooway.control.http.ScimProblem
import java.util.UUID
import org.springframework.http.HttpStatus
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal const val SCIM_LIST = "urn:ietf:params:scim:api:messages:2.0:ListResponse"
private const val SCIM_PATCH = "urn:ietf:params:scim:api:messages:2.0:PatchOp"
private val json = JsonMapper.shared()

internal fun scimInvalid(detail: String, type: String = "invalidValue"): Nothing =
    throw ScimProblem(HttpStatus.BAD_REQUEST, detail, type)
internal fun scimMissing(): Nothing = throw ScimProblem(HttpStatus.NOT_FOUND, "Resource not found.")
internal fun scimConflict(): Nothing = throw ScimProblem(HttpStatus.CONFLICT, "The resource already exists.", "uniqueness")

internal fun JsonNode.attr(name: String): JsonNode? {
    val fields = properties().filter { it.key.equals(name, true) }
    if (fields.size > 1) scimInvalid("Attribute occurs more than once.", "invalidSyntax")
    return fields.singleOrNull()?.value
}

internal fun JsonNode.text(max: Int = 512): String =
    takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() && it.length <= max && it.none(Char::isISOControl) }
        ?: scimInvalid("Expected a nonempty text attribute.")

internal fun scimUserName(value: JsonNode?, existing: String?): String {
    val name = value?.text(254)?.trim() ?: scimInvalid("userName is required.")
    if (existing != null && existing.lowercase() != name.lowercase()) scimInvalid("userName is immutable after creation.", "mutability")
    return existing ?: name
}

internal fun scimUuid(value: String): UUID {
    if (value.length != 36) scimInvalid("Invalid resource identifier.")
    return runCatching { UUID.fromString(value) }.getOrNull()?.takeIf { it.toString().equals(value, true) }
        ?: scimInvalid("Invalid resource identifier.")
}

internal fun scimFilter(raw: String): Pair<String, String> {
    if (raw.length > 2048) scimInvalid("Filter is too long.", "invalidFilter")
    val parts = raw.trim().split(' ', limit = 2)
    val rest = parts.getOrNull(1)?.trimStart().orEmpty()
    val operand = rest.substringBefore(' ')
    val literal = rest.substringAfter(' ', "").trimStart()
    if (!operand.equals("eq", true) || !literal.startsWith('"')) scimInvalid("Expected an attribute eq quoted-value filter.", "invalidFilter")
    val node = try { json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(literal) }
        catch (_: JacksonException) { scimInvalid("Invalid quoted filter value.", "invalidFilter") }
    if (node == null || !node.isString) scimInvalid("Invalid filter value.", "invalidFilter")
    return parts[0] to node.stringValue()
}

internal fun scimDocument(body: JsonNode, kind: String, patch: Boolean = false) {
    if (!body.isObject) scimInvalid("Expected a SCIM object.", "invalidSyntax")
    val schema = if (patch) SCIM_PATCH else if (kind == "user") SCIM_USER else SCIM_GROUP
    val value = body.attr("schemas")?.takeIf { it.isArray && it.size() == 1 }?.first()
    if (value?.takeIf { it.isString }?.stringValue() != schema)
        scimInvalid("Supply the supported SCIM schema.", "invalidSyntax")
    if (patch && body.properties().any { it.key.lowercase() !in setOf("schemas", "operations") })
        scimInvalid("Unsupported PatchOp member.", "invalidSyntax")
}

internal fun scimChanges(old: ObjectNode, body: JsonNode, kind: String, profileFields: MutableSet<String>? = null): ObjectNode {
    scimDocument(body, kind, patch = true)
    val ops = body.attr("Operations")
    if (ops == null || !ops.isArray || ops.size() !in 1..100) scimInvalid("Supply 1 to 100 patch operations.", "invalidSyntax")
    val result = old.deepCopy()
    val touched = if (profileFields == null) null else mutableSetOf<String>()
    for (operation in ops) {
        if (!operation.isObject) scimInvalid("Invalid patch operation.", "invalidSyntax")
        val op = operation.attr("op")?.text(7)?.lowercase()
        if (op == null || op !in setOf("add", "replace", "remove")) scimInvalid("Unsupported patch operation.", "invalidSyntax")
        val path = operation.attr("path")?.text(600)
        val value = operation.attr("value")
        if (op != "remove" && value == null) scimInvalid("A patch value is required.", "invalidSyntax")
        if (path != null) applyAttribute(result, kind, op, path, value, touched)
        else {
            if (op == "remove" || value?.isObject != true) scimInvalid("A path or resource attributes are required.", "noTarget")
            for ((field, next) in value.properties()) applyAttribute(result, kind, op, field, next, touched)
        }
    }
    if (touched != null) profileFields?.addAll(touched)
    return result
}

private fun applyAttribute(result: ObjectNode, kind: String, op: String, path: String, value: JsonNode?, touched: MutableSet<String>?) {
    val field = path.lowercase()
    if (kind == "group" && (field == "members" || field.startsWith("members["))) {
        val members = (result.attr("members") ?: json.createArrayNode()).associateByTo(linkedMapOf()) { memberId(it) }
        if (field == "members") {
            if (op != "add") members.clear()
            if (op != "remove") memberArray(value).forEach { members[memberId(it)] = it }
        } else {
            if (op != "remove" || !field.endsWith(']')) scimInvalid("Unsupported member path.", "invalidPath")
            val (name, id) = scimFilter(path.substringAfter('[').dropLast(1))
            if (!name.equals("value", true)) scimInvalid("Select a member by its value.", "invalidPath")
            members.remove(scimUuid(id))
        }
        result.set("members", json.valueToTree(members.values))
        return
    }
    if (kind == "user" && (field == "emails[type eq \"work\"].value" || field == "emails[primary eq true].value")) {
        val emails = json.createArrayNode()
        if (op != "remove") emails.addObject().put("type", "work").put("value", value!!.text(254))
        result.set("emails", emails)
        touched?.add("email")
        return
    }
    val name = when (field) {
        "displayname" -> "displayName"
        "username" -> if (kind == "user") "userName" else null
        "emails", "active" -> field.takeIf { kind == "user" }
        "id", "externalid", "groups", "meta", "schemas" -> scimInvalid("This attribute cannot be changed.", "mutability")
        else -> null
    } ?: scimInvalid("Unsupported attribute path.", "invalidPath")
    if (op != "remove" && name == "userName") result.put(name, scimUserName(value, result.attr(name)?.text(254)))
    else if (op == "remove") {
        if (name == "userName" || name == "active" || kind == "group" && name == "displayName") scimInvalid("Required attribute cannot be removed.", "mutability")
        result.remove(name)
    } else result.set(name, value!!)
    if (kind == "user" && name == "displayName") touched?.add("displayName")
    if (name == "emails") touched?.add("email")
}

internal fun memberArray(node: JsonNode?): List<JsonNode> {
    if (node == null || !node.isArray || node.size() > 2000) scimInvalid("Supply a bounded list of user members.")
    return node.toList()
}

internal fun memberId(member: JsonNode): UUID {
    if (!member.isObject || member.attr("type")?.text()?.equals("User", true) == false) scimInvalid("Only user members are supported.")
    return scimUuid(member.attr("value")?.text(36) ?: scimInvalid("A member value is required."))
}
