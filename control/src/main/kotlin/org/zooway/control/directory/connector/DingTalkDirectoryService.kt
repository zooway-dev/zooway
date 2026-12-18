package org.zooway.control.directory.connector

import org.zooway.control.directory.DirectoryPerson
import org.zooway.control.directory.DirectorySnapshot
import org.zooway.control.directory.directoryFailure
import java.util.concurrent.TimeUnit
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode

private const val DING_API = "https://api.dingtalk.com"
private const val DING_OAPI = "https://oapi.dingtalk.com"
private data class DingMembership(val departments: Set<String>, var reports: Int = 0)

@Service
internal class DingTalkDirectoryService : CloudDirectory {
    override val kind = "dingtalk"
    override fun read(call: DirectoryHttpCall): DirectorySnapshot = readDingTalk(call)
}

internal fun readDingTalk(call: DirectoryHttpCall): DirectorySnapshot = DingTalkDirectory(call).read()

private class DingTalkDirectory(private val call: DirectoryHttpCall) {
    private var token = ""
    private var renewAt = 0L
    private val rows = CloudDirectoryRows(call.config)
    private val memberships = hashMapOf<String, DingMembership>()

    private fun accessToken(): String {
        val now = System.nanoTime()
        if (token.isNotEmpty() && now - renewAt < 0) return token
        val credential = call.checked(::dingThrottled) {
            call.post("$DING_API/v1.0/oauth2/accessToken", mapOf("appKey" to call.config.appId, "appSecret" to call.secret))
        }
        val ttl = dingNumber(credential.path("expireIn"))?.takeIf { it > 0 }?.coerceAtMost(7200)
            ?: directoryFailure("DingTalk returned an invalid token lifetime.")
        token = dingText(credential.path("accessToken"), 4096)
        renewAt = now + TimeUnit.SECONDS.toNanos(ttl - minOf(60, ttl / 10))
        return token
    }

    fun read(): DirectorySnapshot {
        val root = call.config.rootDepartmentId
        val id = root.toLongOrNull()?.takeIf { it > 0 && it.toString() == root }
            ?: directoryFailure("DingTalk requires a positive numeric root department ID.")
        verifyScope(root, id)
        val detail = post("department/get", mapOf("dept_id" to id))
        if (departmentId(detail.path("dept_id")) != root) directoryFailure("DingTalk returned a different root department.")
        rows.group(root, dingText(detail.path("name"), 120))
        val departments = discover(root)
        for (department in departments) users(department, departments)
        if (memberships.values.any { it.departments.size != it.reports })
            directoryFailure("DingTalk member and department rosters disagree; retry the full read.")
        if (call.config.readDismissions) dismissions()
        verifyScope(root, id)
        return rows.snapshot().copy(verifiedMembershipScopes = departments, scopeGrants = setOf("department:$root"))
    }

    private fun verifyScope(root: String, id: Long) {
        val response = legacy { call.get("$DING_OAPI/auth/scopes", mapOf("access_token" to accessToken())) }
        val conditions = response.path("condition_field")
        if (!conditions.isMissingNode && (!conditions.isArray || conditions.size() > 0))
            directoryFailure("DingTalk returned conditional grants; full department coverage could not be verified.")
        val granted = dingArray(response.path("auth_org_scopes").path("authed_dept")).mapTo(hashSetOf(), ::departmentId)
        if ("1" in granted || root in granted) return
        if (granted.isEmpty() || root == "1") directoryFailure("DingTalk has no grant covering the configured department.")
        val parents = dingArray(post("department/listparentbydept", mapOf("dept_id" to id)).path("parent_id_list")).map(::departmentId)
        if (parents.firstOrNull() != root || parents.lastOrNull() != "1" || parents.size != parents.distinct().size || parents.none(granted::contains))
            directoryFailure("DingTalk has no verifiable grant covering the configured department.")
    }

    private fun discover(root: String): Set<String> {
        val departments = linkedSetOf(root)
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            for (child in dingArray(post("department/listsub", mapOf("dept_id" to parent.toLong())))) {
                val id = departmentId(child.path("dept_id"))
                if (departmentId(child.path("parent_id")) != parent || !departments.add(id))
                    directoryFailure("DingTalk returned a duplicate or misplaced department.")
                rows.group(id, dingText(child.path("name"), 120), parent)
                queue.addLast(id)
            }
        }
        return departments
    }

    private fun users(department: String, visible: Set<String>) {
        var cursor = 0L
        val visited = hashSetOf<Long>()
        val seen = hashSetOf<String>()
        while (visited.add(cursor)) {
            val page = post("user/list", mapOf("dept_id" to department.toLong(), "cursor" to cursor,
                "size" to 100, "contain_access_limit" to true))
            val people = dingArray(page.path("list"))
            if (people.size > 100) directoryFailure("DingTalk returned too many users in a requested page.")
            for (person in people) {
                val subject = dingText(person.path("userid"), 64)
                if (!seen.add(subject)) directoryFailure("DingTalk repeated a member within a department.")
                user(subject, person, department, visible)
            }
            if (!dingBoolean(page.path("has_more"))) return
            if (people.isEmpty()) directoryFailure("DingTalk returned an empty intermediate user page.")
            cursor = dingNumber(page.path("next_cursor")) ?: directoryFailure("DingTalk omitted a valid next user cursor.")
        }
        directoryFailure("DingTalk repeated a user page cursor.")
    }

    private fun user(subject: String, item: JsonNode, department: String, visible: Set<String>) {
        val groups = dingArray(item.path("dept_id_list")).mapTo(linkedSetOf(), ::departmentId)
        if (department !in groups) directoryFailure("DingTalk returned a user outside the requested department.")
        if (call.config.rootDepartmentId == "1" && !visible.containsAll(groups))
            directoryFailure("The full DingTalk directory omitted a department reported by a member.")
        val activated = dingBoolean(item.path("active"))
        val disabled = item.hasNonNull("disable_status") && dingBoolean(item.path("disable_status"))
        if (!activated && !disabled) {
            rows.pending(subject)
            return
        }
        val email = listOf(item.path("org_email"), item.path("email")).firstNotNullOfOrNull { value ->
            value.takeIf { it.isString }?.stringValue()?.takeIf(String::isNotBlank)
        }
        val departments = groups.intersect(visible)
        val membership = memberships.getOrPut(subject) { DingMembership(departments) }
        if (membership.departments != departments) directoryFailure("DingTalk member departments changed during pagination.")
        membership.reports++
        val display = item.path("name").takeIf { it.isString }?.stringValue().orEmpty()
        rows.person(DirectoryPerson(subject, subject, display, email.orEmpty(), active = !disabled, groups = departments))
    }

    private fun dismissions() {
        val visited = hashSetOf<Long>()
        var cursor = 0L
        while (visited.add(cursor)) {
            val page = call.checked(::dingThrottled) {
                call.get("$DING_API/v1.0/hrm/employees/dismissions", mapOf("nextToken" to cursor.toString(), "maxResults" to "50"),
                    mapOf("x-acs-dingtalk-access-token" to accessToken()))
            }
            val more = page.path("hasMore")
            if (!more.isBoolean) directoryFailure("DingTalk omitted the HR list completion flag.")
            val list = page.get("userIdList")
            val people = if (list == null || list.isNull) emptyList() else dingArray(list)
            if (people.size > 50) directoryFailure("DingTalk returned too many HR users in a requested page.")
            for (person in people) rows.departed(dingText(person, 64))
            if (!more.booleanValue()) return
            if (people.isEmpty()) directoryFailure("DingTalk returned an empty intermediate HR page.")
            cursor = dingNumber(page.path("nextToken")) ?: directoryFailure("DingTalk omitted a valid next HR cursor.")
        }
        directoryFailure("DingTalk repeated an HR page cursor.")
    }

    private fun post(path: String, body: Map<String, Any>): JsonNode =
        legacy { call.post("$DING_OAPI/topapi/v2/$path", body, mapOf("access_token" to accessToken())) }.path("result")

    private fun legacy(request: () -> JsonNode): JsonNode {
        val response = call.checked(::dingThrottled, request)
        if (dingNumber(response.path("errcode")) != 0L) directoryFailure("DingTalk rejected the directory request; check credentials and grants.")
        return response
    }
}

private fun dingThrottled(node: JsonNode) = when (dingNumber(node.path("errcode"))) { 90002L, 90018L -> true; else -> false }

// Legacy DingTalk examples quote numeric IDs/cursors and booleans despite their typed schema.
private fun dingNumber(value: JsonNode): Long? {
    if (value.isIntegralNumber && value.canConvertToLong()) return value.longValue().takeIf { it >= 0 }
    if (!value.isString) return null
    val text = value.stringValue()
    return text.takeIf { it.length in 1..19 && it.all { digit -> digit in '0'..'9' } }?.toLongOrNull()
}

private fun departmentId(node: JsonNode): String = dingNumber(node)?.takeIf { it > 0 }?.toString()
    ?: directoryFailure("DingTalk returned an invalid department identifier.")

private fun dingBoolean(value: JsonNode): Boolean {
    if (value.isBoolean) return value.booleanValue()
    if (value.isString) value.stringValue().toBooleanStrictOrNull()?.let { return it }
    directoryFailure("DingTalk omitted a required boolean attribute.")
}

private fun dingText(value: JsonNode, max: Int): String = value.takeIf { it.isString }?.stringValue()
    ?.takeIf { it.isNotBlank() && it.length <= max && it.none(Char::isISOControl) }
    ?: directoryFailure("DingTalk omitted a required text attribute.")

private fun dingArray(node: JsonNode): Collection<JsonNode> {
    if (!node.isArray) directoryFailure("DingTalk returned an incomplete directory collection.")
    return node.values()
}
