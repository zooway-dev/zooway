package org.zooway.control.directory.connector

import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.idp.normalizedWeComSubject
import org.zooway.control.directory.DirectoryPerson
import org.zooway.control.directory.DirectorySnapshot
import org.zooway.control.directory.MAX_DIRECTORY_ENTRIES
import org.zooway.control.directory.directoryFailure
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode

@Service
internal class WeComDirectoryService : CloudDirectory {
    override val kind = "wecom"
    override fun read(call: DirectoryHttpCall): DirectorySnapshot = readWeCom(call)
}

internal fun readWeCom(call: DirectoryHttpCall): DirectorySnapshot = WeComDirectory(call).read()

internal fun weComSubject(value: String): String =
    normalizedWeComSubject(value) ?: directoryFailure("WeCom returned an invalid member account.")

private const val WECOM_API = "https://qyapi.weixin.qq.com/cgi-bin/"
private const val MAX_WECOM_ANCESTOR_LOOKUPS = 32

private fun number(value: JsonNode): Long {
    if (!value.isIntegralNumber || !value.canConvertToLong()) directoryFailure("WeCom returned an invalid numeric field.")
    return value.longValue()
}

private fun department(value: JsonNode, parent: Boolean = false): String {
    val id = number(value)
    if (id < 0 || id == 0L && !parent) directoryFailure("WeCom returned an invalid department ID.")
    return id.toString()
}

private fun elements(value: JsonNode): Collection<JsonNode> {
    if (!value.isArray) directoryFailure("WeCom omitted a required directory list.")
    return value.values()
}

private fun text(value: JsonNode): String = if (value.isString) value.stringValue() else ""

private data class WeComGrants(val departments: Set<String>, val users: Set<String>, val tags: Set<String>)
private data class WeComMember(val person: DirectoryPerson, val status: Long, val seenIn: MutableSet<String>)

private class WeComDirectory(private val call: DirectoryHttpCall) {
    private val config = call.config
    private var token = ""
    private var renewed = false
    private var memberships = 0

    fun read(): DirectorySnapshot {
        token = accessToken()
        val grants = grants()
        val tree = departments()
        val ancestors = outsideAncestors(tree, grants.departments)
        val ancestorGrant = ancestors.lastOrNull()?.takeIf { it in grants.departments }
        val verified = verifiedScopes(tree, grants.departments, ancestorGrant != null)
        val wholeCompany = config.rootDepartmentId == "1" && "1" in grants.departments
        val rows = CloudDirectoryRows(config)
        val members = mutableMapOf<String,WeComMember>()
        for ((id, parent) in tree) {
            val detail = get("department/get", mapOf("id" to id)).path("department")
            if (parentOf(detail, id) != parent)
                directoryFailure("The WeCom department tree changed during the read.")
            rows.group(id, text(detail.path("name")), if (id == config.rootDepartmentId) "" else parent)
            val users = get("user/list", mapOf("department_id" to id)).path("userlist")
            for (user in elements(users)) member(members, tree.keys, id, user, wholeCompany)
        }
        if (tree != departments() || ancestors != outsideAncestors(tree, grants.departments))
            directoryFailure("The WeCom department tree changed during the read.")
        if (grants != grants()) directoryFailure("The WeCom application visibility changed during the read.")
        for ((subject, member) in members) {
            if (member.person.groups.any { it in verified && it !in member.seenIn })
                directoryFailure("The WeCom member and department rosters disagreed during the read.")
            if (member.status == 4L) rows.pending(subject) else rows.person(member.person)
        }
        // A new or removed descendant changes the tree; the configured department grant itself remains the same.
        val markers = grants.departments.filter { it == "1" || it in tree || it == tree[config.rootDepartmentId] || it == ancestorGrant }
            .mapTo(mutableSetOf()) { "department:$it" }
        // Personal and tag grants do not establish a complete department roster. Track revoked grants without storing raw user IDs.
        grants.users.mapTo(markers) { "user:${credentialDigest(it)}" }
        grants.tags.mapTo(markers) { "tag:$it" }
        return rows.snapshot().copy(verifiedMembershipScopes = verified, scopeGrants = markers)
    }

    private fun departments(): Map<String,String> {
        val ids = elements(get("department/simplelist", mapOf("id" to config.rootDepartmentId)).path("department_id"))
        if (ids.size > MAX_DIRECTORY_ENTRIES) directoryFailure("The WeCom directory exceeds the configured snapshot limit.")
        val tree = mutableMapOf<String,String>()
        for (entry in ids) {
            val id = department(entry.path("id"))
            val parent = department(entry.path("parentid"), parent = true)
            if (tree.put(id, parent) != null || (id == "1") != (parent == "0"))
                directoryFailure("WeCom returned a repeated department or an invalid root.")
        }
        if (config.rootDepartmentId !in tree) directoryFailure("The configured WeCom root department is no longer visible.")
        return tree
    }

    private fun parentOf(detail: JsonNode, requested: String): String {
        val parent = department(detail.path("parentid"), parent = true)
        if (department(detail.path("id")) != requested || (requested == "1") != (parent == "0"))
            directoryFailure("WeCom returned a different department or an invalid parent.")
        return parent
    }

    // The root-scoped simplelist omits its ancestors. Only follow parent pointers when an outside grant could cover this root.
    private fun outsideAncestors(tree: Map<String,String>, granted: Set<String>): List<String> {
        val root = config.rootDepartmentId
        var id = tree.getValue(root)
        if (root == "1" || id == "1" || "1" in granted || root in granted || id in granted || granted.all { it in tree })
            return emptyList()
        val chain = linkedSetOf<String>()
        while (true) {
            if (id in tree || !chain.add(id)) directoryFailure("WeCom returned a cycle in the department ancestry.")
            if (id == "1" || id in granted) break
            if (chain.size > MAX_WECOM_ANCESTOR_LOOKUPS) directoryFailure("The WeCom department ancestry exceeds the read limit.")
            val reply = authenticated("department/get", mapOf("id" to id))
            // The app may read the configured subtree without permission to inspect a parent above it.
            if (number(reply.path("errcode")) == 60011L) break
            checkReply(reply)
            id = parentOf(reply.path("department"), id)
        }
        return chain.toList()
    }

    private fun verifiedScopes(tree: Map<String,String>, granted: Set<String>, ancestorCoversRoot: Boolean): Set<String> {
        val root = config.rootDepartmentId
        val children = tree.keys.groupBy { tree.getValue(it) }
        val queue = ArrayDeque<String>()
        queue.add(root)
        val visited = mutableSetOf<String>()
        val verified = mutableSetOf<String>()
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (!visited.add(id)) directoryFailure("WeCom returned a cycle in the department tree.")
            val parent = tree.getValue(id)
            if (ancestorCoversRoot || "1" in granted || id in granted || parent in granted || parent in verified) verified.add(id)
            for (child in children[id].orEmpty()) queue.add(child)
        }
        if (visited.size != tree.size) directoryFailure("WeCom returned departments outside the requested root.")
        return verified
    }

    private fun member(members: MutableMap<String,WeComMember>, known: Set<String>, id: String, entry: JsonNode, wholeCompany: Boolean) {
        val subject = weComSubject(text(entry.path("userid")))
        val status = number(entry.path("status"))
        if (status != 1L && status != 2L && status != 4L && status != 5L) directoryFailure("WeCom returned an unknown member status.")
        val assigned = elements(entry.path("department")).mapTo(sortedSetOf()) { department(it) }
        if (wholeCompany && !known.containsAll(assigned))
            directoryFailure("The full WeCom directory omitted a department reported by a member.")
        assigned.retainAll(known)
        if (id !in assigned) directoryFailure("A WeCom member did not belong to the department that returned it.")
        val main = entry.path("main_department").takeIf { it.isIntegralNumber }?.let { number(it).toString() }
        val person = DirectoryPerson(subject, subject, text(entry.path("name")), entry.directoryEmail(subject,"biz_mail"), status == 1L, assigned,
            main?.takeIf { it in assigned } ?: assigned.first())
        val previous = members[subject]
        if (previous == null) {
            memberships += assigned.size
            if (members.size + known.size >= MAX_DIRECTORY_ENTRIES || memberships > 32 * MAX_DIRECTORY_ENTRIES)
                directoryFailure("The WeCom directory exceeds the configured snapshot limit.")
            members[subject] = WeComMember(person, status, mutableSetOf(id))
        } else if (previous.person != person || previous.status != status || !previous.seenIn.add(id)) {
            directoryFailure("WeCom returned conflicting or repeated membership information.")
        }
    }

    private fun grants(): WeComGrants {
        val app = get("agent/get", mapOf("agentid" to config.agentId))
        if (department(app.path("agentid")) != config.agentId || number(app.path("close")) != 0L)
            directoryFailure("The configured WeCom internal application is unavailable.")
        fun items(container: String, key: String): Collection<JsonNode> {
            val value = app.path(container)
            if (value.isMissingNode || value.isObject && value.size() == 0) return emptyList()
            return elements(value.path(key))
        }
        return WeComGrants(items("allow_partys", "partyid").mapTo(mutableSetOf()) { department(it) },
            items("allow_userinfos", "user").mapTo(mutableSetOf()) { weComSubject(text(it.path("userid"))) },
            items("allow_tags", "tagid").mapTo(mutableSetOf()) { department(it) })
    }

    private fun accessToken(): String {
        val reply = request("gettoken", mapOf("corpid" to config.appId, "corpsecret" to call.secret))
        checkReply(reply)
        val value = text(reply.path("access_token"))
        if (value.isBlank() || value.length > 8192 || value.any { it.isWhitespace() || it.isISOControl() })
            directoryFailure("WeCom did not issue a usable access token.")
        return value
    }

    private fun get(path: String, query: Map<String,String>) = authenticated(path, query).also(::checkReply)

    private fun authenticated(path: String, query: Map<String,String>): JsonNode {
        var reply = request(path, query + ("access_token" to token))
        val code = number(reply.path("errcode"))
        if ((code == 40014L || code == 42001L) && !renewed) {
            renewed = true
            token = accessToken()
            reply = request(path, query + ("access_token" to token))
        }
        return reply
    }

    private fun request(path: String, query: Map<String,String>) =
        call.checked({
            val code = number(it.path("errcode"))
            code == 45009L || code == 45033L
        }) {
            call.get(WECOM_API + path, query)
        }

    private fun checkReply(reply: JsonNode) {
        when (number(reply.path("errcode"))) {
            0L -> return
            60011L, 60111L, 60003L, 48002L -> directoryFailure("WeCom could not read the configured directory scope. Check application visibility and permissions.")
            60020L -> directoryFailure("WeCom rejected the server address. Check the application's trusted IP settings.")
            40013L, 40014L, 40001L, 42001L -> directoryFailure("WeCom rejected the internal application credentials.")
            else -> directoryFailure("The WeCom directory request failed. Check the internal application and its permissions.")
        }
    }
}
