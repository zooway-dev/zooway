package org.zooway.control.directory.scim

import org.zooway.common.access.SCIM_BASE
import org.zooway.common.access.SCIM_GROUP
import org.zooway.common.access.SCIM_USER
import org.zooway.common.id.UuidV7
import org.zooway.control.directory.DirectoryGroup
import org.zooway.control.directory.DirectoryObject
import org.zooway.control.directory.DirectoryPerson
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.LOCAL_SCIM_ID
import org.zooway.control.directory.MAX_DIRECTORY_ENTRIES
import org.zooway.control.directory.store.DirectoryObjectQuery
import org.zooway.control.directory.sync.DirectoryChangeService
import org.zooway.control.directory.sync.DirectoryRunService
import java.util.UUID
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

@Service
internal class ScimResourceFacade(
    private val objects: DirectoryObjectQuery,
    private val changes: DirectoryChangeService,
    private val runs: DirectoryRunService,
) {
    private val json = JsonMapper.shared()
    private val common = setOf("schemas","id","externalid","meta")
    private val userFields = common + setOf("username","displayname","name","active","emails","groups")
    private val groupFields = common + setOf("displayname","members")

    fun read(source: DirectorySource, collection: String, id: String?, query: Map<String, String>): JsonNode =
        objects.scimView { resources(source, collection, id, query) }

    private fun resources(source: DirectorySource, collection: String, id: String?, query: Map<String, String>): JsonNode {
        if (collection !in setOf("Users","Groups")) return scimDiscovery(collection, id)
        val kind = kind(collection)
        val selected = query["attributes"]?.let(::fields)
        val excluded = query["excludedAttributes"]?.let(::fields).orEmpty()
        if (selected != null && excluded.isNotEmpty()) scimInvalid("Choose attributes or excludedAttributes.")
        if (query.keys.any { it !in setOf("filter","startIndex","count","attributes","excludedAttributes") })
            scimInvalid("Unsupported resource query.")
        fun include(name: String) = name !in excluded && (selected == null || name in selected)
        fun output(rows: List<DirectoryObject>): List<ObjectNode> {
            val docs = render(source.id, rows, include("members"), include("groups"))
            for (doc in docs) doc.propertyNames().filter { it !in setOf("schemas","id") && !include(it.lowercase()) }.forEach(doc::remove)
            return docs
        }
        if (id != null) return output(listOf(objects.get(source.id, kind, scimUuid(id)) ?: scimMissing())).single()
        val first = pageNumber(query, "startIndex", 1).coerceAtLeast(1)
        if (first - 1 > MAX_DIRECTORY_ENTRIES) scimInvalid("startIndex must be at most ${MAX_DIRECTORY_ENTRIES + 1}. Narrow the filter.")
        val count = pageNumber(query, "count", 100).coerceIn(0,200)
        val filter = query["filter"]?.let(::scimFilter)
        val attr = filter?.first?.lowercase()
        if (attr != null && attr !in setOf("id","externalid","displayname") && !(kind == "user" && attr == "username"))
            scimInvalid("Unsupported filter attribute.", "invalidFilter")
        if (attr == "externalid" && filter.second.startsWith(LOCAL_SCIM_ID)) return scimList(first, 0, emptyList())
        val (total, rows) = objects.page(source.id, kind, first - 1, count, attr, filter?.second)
        return scimList(first, total, output(rows))
    }

    fun write(source: DirectorySource, collection: String, id: UUID?, verb: String, body: JsonNode): ObjectNode {
        val kind = kind(collection)
        val operation = when (verb) { "POST" -> "create"; "PATCH" -> "patch"; else -> "replace" }
        return runs.scim(source, "scim.$kind.$operation") {
            val old = id?.let { objects.get(source.id, kind, it) ?: scimMissing() }
            val profileFields = if (verb == "PATCH" && kind == "user") mutableSetOf<String>() else null
            val input = if (verb == "PATCH") {
                val previous = render(source.id, listOf(old!!), true, false).single()
                previous.remove("active") // Only a false sent in this request can revoke an account.
                scimChanges(previous, body, kind, profileFields)
            } else { scimDocument(body, kind); body }
            val allowed = if (kind == "user") userFields else groupFields
            if (input.properties().any { it.key.lowercase() !in allowed }) scimInvalid("Unsupported writable resource attribute.", "invalidPath")
            val external = input.attr("externalId")?.text()
            if (external?.startsWith(LOCAL_SCIM_ID) == true) scimInvalid("Reserved external identifier.")
            if (old != null && external != null && external != old.externalId) scimInvalid("externalId is immutable.", "mutability")
            val stable = old?.externalId ?: external ?: LOCAL_SCIM_ID + UuidV7.create()
            if (old == null) {
                if (objects.byExternal(source.id, kind, stable) != null) scimConflict()
                runs.reserveScimObject(source.id)
            }
            val saved = if (kind == "user") saveUser(source, stable, old, input, profileFields) else saveGroup(source, stable, old, input)
            render(source.id, listOf(objects.get(source.id, kind, saved) ?: scimMissing()), true, true).single()
        }
    }

    fun delete(source: DirectorySource, collection: String, id: UUID) {
        val kind = kind(collection)
        runs.scim(source, "scim.$kind.delete") {
            val item = objects.get(source.id, kind, id) ?: scimMissing()
            if (kind == "user") changes.deleteUser(source, item.externalId) else changes.deleteGroup(source, item.externalId)
            runs.releaseScimObject(source.id)
        }
    }

    private fun saveUser(source: DirectorySource, stable: String, old: DirectoryObject?, input: JsonNode, profileFields: Set<String>?): UUID {
        val previous = old?.person()
        val username = scimUserName(input.attr("userName"), previous?.username)
        val other = objects.page(source.id, "user", 0, 1, "userName", username).second.firstOrNull()
        if (other != null && other.id != old?.id) scimConflict()
        val active = input.attr("active")?.let { if (it.isBoolean) it.booleanValue() else scimInvalid("active must be boolean.") }
        val name = input.attr("name")
        if (name != null && !name.isObject) scimInvalid("name must be an object.")
        val display = input.attr("displayName")?.text(120) ?: name?.attr("formatted")?.text(120)
            ?: listOfNotNull(name?.attr("givenName")?.text(120),name?.attr("familyName")?.text(120)).joinToString(" ")
        if (display.length > 120) scimInvalid("Display name is too long.")
        return changes.upsertUser(source, DirectoryPerson(stable, username, display, email(input.attr("emails")),
            active ?: previous?.active ?: true, previous?.groups.orEmpty(), previous?.scope ?: "default"),
            explicitDisable = active == false, profileFields = profileFields)
    }

    private fun email(node: JsonNode?): String {
        if (node == null) return ""
        if (!node.isArray || node.size() > 1) scimInvalid("Supply one work email address.")
        val item = node.firstOrNull() ?: return ""
        return item.attr("value")?.text(254) ?: scimInvalid("An email value is required.")
    }

    private fun saveGroup(source: DirectorySource, stable: String, old: DirectoryObject?, input: JsonNode): UUID {
        val name = input.attr("displayName")?.text(120) ?: scimInvalid("Group displayName is required.")
        val ids = input.attr("members")?.let(::memberArray).orEmpty().mapTo(linkedSetOf(),::memberId)
        val members = objects.byIds(source.id,"user",ids)
        if (members.size != ids.size) scimInvalid("Member is unknown in this directory.")
        val subjects = members.mapTo(linkedSetOf()) { it.externalId }
        val previous = old?.group()
        val id = changes.upsertGroup(source, DirectoryGroup(stable, name, previous?.parentId.orEmpty(), previous?.scope ?: "default"),
            managesParent = false)
        changes.groupMembers(source, stable, subjects)
        return id
    }

    private fun render(source: String, rows: List<DirectoryObject>, withMembers: Boolean, withGroups: Boolean): List<ObjectNode> {
        val listed = rows.filter { withMembers && it.type == "group" }.associate { it.externalId to mutableListOf<DirectoryObject>() }
        for (member in objects.membersFor(source, listed.keys)) {
            for (group in member.person().groups) listed[group]?.add(member)
        }
        val referenced = rows.filter { withGroups && it.type == "user" }.flatMapTo(mutableSetOf()) { it.person().groups }
        val groups = objects.byExternals(source,"group",referenced).associateBy { it.externalId }
        return rows.map { row -> document(source, row, listed[row.externalId], groups) }
    }

    private fun document(source: String, row: DirectoryObject, members: List<DirectoryObject>?, groups: Map<String,DirectoryObject>): ObjectNode {
        val user = row.type == "user"
        val path = "$SCIM_BASE/$source/" + (if (user) "Users/" else "Groups/") + row.id
        val out = json.createObjectNode().put("id",row.id.toString())
        out.putArray("schemas").add(if (user) SCIM_USER else SCIM_GROUP)
        out.putObject("meta").put("resourceType", if (user) "User" else "Group").put("location",path)
        if (!row.externalId.startsWith(LOCAL_SCIM_ID)) out.put("externalId", row.externalId)
        if (!user) {
            out.put("displayName",row.group().name)
            if (members != null) {
                val values = out.putArray("members")
                for (member in members) values.addObject().put("value",member.id.toString()).put("type","User")
            }
            return out
        }
        val person = row.person()
        out.put("userName",person.username).put("active",person.active)
        if (person.displayName.isNotEmpty()) out.put("displayName",person.displayName)
        if (person.email.isNotEmpty()) out.putArray("emails").addObject().put("value",person.email).put("type","work").put("primary",true)
        if (groups.isNotEmpty() && person.groups.isNotEmpty()) {
            val values = out.putArray("groups")
            for (external in person.groups.sorted()) {
                val group = groups[external] ?: continue
                values.addObject().put("value",group.id.toString()).put("display",group.group().name).put("type","direct")
            }
        }
        return out
    }

    private fun kind(value: String) = when (value) { "Users" -> "user"; "Groups" -> "group"; else -> scimMissing() }
    private fun fields(value: String) = value.split(',').mapTo(hashSetOf()) { it.trim().lowercase().substringBefore('.') }
    private fun pageNumber(query: Map<String, String>, key: String, default: Int) =
        query[key]?.let { it.toIntOrNull() ?: scimInvalid("Invalid page range.") } ?: default
}
