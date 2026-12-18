package org.zooway.control.directory.connector

import org.zooway.control.directory.DirectoryPerson
import org.zooway.control.directory.DirectorySnapshot
import org.zooway.control.directory.MAX_DIRECTORY_ENTRIES
import org.zooway.control.directory.directoryFailure
import java.util.concurrent.TimeUnit
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode

private const val FEISHU_CONTACTS = "https://open.feishu.cn/open-apis/contact/v3"
private const val FEISHU_TOKEN = "https://accounts.feishu.cn/oauth/v3/token"
private val feishuIds = mapOf("user_id_type" to "open_id", "department_id_type" to "open_department_id")

@Service
internal class FeishuDirectoryService : CloudDirectory {
    override val kind = "feishu"
    override fun read(call: DirectoryHttpCall): DirectorySnapshot = readFeishu(call)
}

internal fun readFeishu(call: DirectoryHttpCall): DirectorySnapshot = FeishuContacts(call).read()

private class FeishuContacts(private val call: DirectoryHttpCall) {
    private val root = call.config.rootDepartmentId
    private val rows = CloudDirectoryRows(call.config)
    private val departments = linkedSetOf<String>()
    private val users = mutableMapOf<String, FeishuMember>()
    private var memberships = 0
    private var bearer = ""
    private var renewAt = 0L

    fun read(): DirectorySnapshot {
        departmentId(root)
        if (root != "0") {
            val entry = get("/departments/$root", feishuIds).path("department")
            if (entry.department() != root || departmentId(entry.text("parent_department_id")) == root)
                incompleteFeishu()
            rows.group(root, entry.text("name"))
        }
        departments.add(root)
        val direct = indexedDepartments()
        for (id in departments) {
            pages("/users/find_by_department", feishuIds + ("department_id" to id)) { item -> member(item, id) }
        }
        // The API has no snapshot version. Recheck access to the configured root and its direct children
        // before submitting the view; a silent omission of one employee still cannot establish departure.
        val rechecked = mutableSetOf<String>()
        children(root) { id, _ -> if (!rechecked.add(id)) incompleteFeishu() }
        if (direct != rechecked) incompleteFeishu()
        for (member in users.values) {
            if (member.remaining.isNotEmpty()) incompleteFeishu()
            if (member.pending) rows.pending(member.person.subject)
            else rows.person(member.person.copy(groups = member.person.groups - "0"))
        }
        return rows.snapshot().copy(verifiedMembershipScopes = departments, scopeGrants = setOf("department:$root"))
    }

    private fun indexedDepartments(): Set<String> {
        val queue = ArrayDeque(listOf(root))
        val direct = mutableSetOf<String>()
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            children(parent) { id, department ->
                if (!departments.add(id)) incompleteFeishu()
                rows.group(id, department.text("name"), if (parent == "0") "" else parent)
                if (parent == root) direct.add(id)
                queue.addLast(id)
            }
        }
        return direct
    }

    private fun children(parent: String, visit: (String, JsonNode) -> Unit) {
        pages("/departments/$parent/children", feishuIds + ("fetch_child" to "false")) { item ->
            val id = item.department()
            if (id == "0" || item.text("parent_department_id") != parent) incompleteFeishu()
            visit(id, item)
        }
    }

    private fun member(item: JsonNode, department: String) {
        val subject = item.text("open_id")
        if (!subject.startsWith("ou_") || subject.length !in 4..256 ||
            subject.any { it.isWhitespace() || it.isISOControl() }) incompleteFeishu()
        val claimed = item.path("department_ids")
        if (!claimed.isArray || claimed.isEmpty || claimed.size() > MAX_DIRECTORY_ENTRIES) incompleteFeishu()
        val within = linkedSetOf<String>()
        for (value in claimed) {
            val id = departmentId(value.takeIf { it.isString }?.stringValue() ?: incompleteFeishu())
            if (id in departments) {
                if (!within.add(id)) incompleteFeishu()
            } else if (root == "0") incompleteFeishu()
        }
        if (department !in within) incompleteFeishu()
        val status = item.path("status")
        val frozen = status.flag("is_frozen")
        val resigned = status.flag("is_resigned")
        val unjoined = status.flag("is_unjoin")
        val activated = status.flag("is_activated")
        val exited = status.has("is_exited") && status.flag("is_exited")
        val active = !frozen && !resigned
        val pending = active && (unjoined || !activated || exited)
        val email = item.directoryEmail(subject,"enterprise_email")
        val person = DirectoryPerson(subject, subject, item.optionalText("name"), email, active, within)
        val found = users.getOrPut(subject) {
            memberships += within.size
            if (memberships > 32 * MAX_DIRECTORY_ENTRIES) incompleteFeishu()
            if (users.size + departments.size - (if (root == "0") 1 else 0) >= MAX_DIRECTORY_ENTRIES) incompleteFeishu()
            FeishuMember(person, pending, within.toMutableSet())
        }
        if (found.person != person || found.pending != pending || !found.remaining.remove(department)) incompleteFeishu()
    }

    private fun pages(path: String, query: Map<String,String>, visit: (JsonNode) -> Unit) {
        val seen = mutableSetOf<String>()
        var token = ""
        do {
            val params = if (token.isEmpty()) query else query + ("page_token" to token)
            val data = get(path, params + ("page_size" to "50"))
            val more = data.flag("has_more")
            val items = data.get("items")?.takeUnless { it.isNull }
            if (items != null && (!items.isArray || items.size() > 50)) incompleteFeishu()
            if (more && (items == null || items.isEmpty)) incompleteFeishu()
            items?.values()?.forEach(visit)
            token = data.optionalText("page_token")
            if (more != token.isNotEmpty() || token.length > 8192 || more && !seen.add(token)) incompleteFeishu()
        } while (more)
    }

    private fun get(path: String, query: Map<String,String>): JsonNode {
        val headers = mapOf("Authorization" to "Bearer ${token()}")
        val data = checked { call.get(FEISHU_CONTACTS + path, query, headers) }.path("data")
        if (!data.isObject) incompleteFeishu()
        return data
    }

    private fun token(): String {
        val now = System.nanoTime()
        if (bearer.isNotEmpty() && now - renewAt < 0L) return bearer
        val result = checked { call.post(FEISHU_TOKEN, mapOf("grant_type" to "client_credentials",
            "client_id" to call.config.appId, "client_secret" to call.secret)) }
        val ttl = result.path("expires_in")
        if (!ttl.isIntegralNumber || !ttl.canConvertToLong() || ttl.longValue() <= 0 ||
            !result.text("token_type").equals("Bearer",ignoreCase = true)) incompleteFeishu()
        val value = result.text("access_token")
        if (value.any { it.isWhitespace() || it.isISOControl() }) incompleteFeishu()
        val seconds = minOf(ttl.longValue(),7200L)
        // Keep the credential for this read only and refresh it before the provider's expiry.
        renewAt = now + TimeUnit.SECONDS.toNanos(seconds - minOf(60L, seconds / 10))
        bearer = value
        return value
    }

    private fun checked(request: () -> JsonNode): JsonNode {
        val result = call.checked({ it.path("code").asInt(-1) == 99991400 }, request)
        val code = result.path("code")
        if (!code.isIntegralNumber || !code.canConvertToInt() || code.intValue() != 0)
            directoryFailure("Feishu declined the directory request. Check the application credentials, field permissions and department scope.")
        return result
    }
}

private data class FeishuMember(val person: DirectoryPerson, val pending: Boolean, val remaining: MutableSet<String>)

private fun JsonNode.department(): String {
    if (path("status").flag("is_deleted")) incompleteFeishu()
    return departmentId(text("open_department_id"))
}

private fun departmentId(id: String): String {
    if (id != "0" && !feishuDepartmentId(id)) incompleteFeishu()
    return id
}

private fun JsonNode.text(key: String): String =
    path(key).takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() } ?: incompleteFeishu()

private fun JsonNode.optionalText(key: String): String {
    val value = get(key) ?: return ""
    if (value.isNull) return ""
    return value.takeIf { it.isString }?.stringValue() ?: incompleteFeishu()
}

private fun JsonNode.flag(key: String): Boolean = path(key).takeIf { it.isBoolean }?.booleanValue() ?: incompleteFeishu()
private fun incompleteFeishu(): Nothing = directoryFailure("The Feishu directory returned incomplete or inconsistent fields, membership or pagination. Verify its read permissions and retry.")
