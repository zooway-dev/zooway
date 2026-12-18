package org.zooway.control.directory.connector

import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.directory.DirectoryGroup
import org.zooway.control.directory.DirectoryPerson
import org.zooway.control.directory.DirectorySnapshot
import org.zooway.control.directory.MAX_DIRECTORY_ENTRIES
import org.zooway.control.directory.directoryFailure
import tools.jackson.databind.JsonNode

internal fun JsonNode.directoryEmail(subject: String, fallback: String): String {
    for (field in listOf("email",fallback)) {
        val value = path(field).takeIf { it.isString }?.stringValue() ?: continue
        val email = ExternalPrincipal.fromProviderProfile(subject,subject,value,null).email
        if (email.isNotEmpty()) return email
    }
    return ""
}

/** A complete vendor response is materialized before acquiring the application transaction. */
internal class CloudDirectoryRows(private val config: CloudDirectoryConfig) {
    private val groups = linkedMapOf<String,DirectoryGroup>()
    private val users = linkedMapOf<String,DirectoryPerson>()
    private val pending = linkedSetOf<String>()
    private val departures = linkedSetOf<String>()
    private var memberships = 0

    fun group(id: String, name: String, parent: String = "") {
        if (id.isBlank() || id.length > 256 || id.any(Char::isISOControl) || name.isBlank() ||
            name.length > 120 || name.any(Char::isISOControl)) directoryFailure("Unreadable directory department.")
        if (groups.putIfAbsent(id,DirectoryGroup(id,name,parent,id)) != null)
            directoryFailure("The directory returned a duplicate department.")
        checkSize()
    }

    fun person(person: DirectoryPerson) {
        val key = person.subject
        checkSubject(key)
        if (key in pending || key in departures) directoryFailure("Contradictory employee states. Retry a complete directory read.")
        val profile = ExternalPrincipal.fromProviderProfile(key,person.username,person.email,person.displayName)
        val clean = person.copy(displayName=profile.displayName,email=profile.email)
        val old = users[key]
        if (old != null && old.copy(groups=clean.groups,scope=clean.scope) != clean)
            directoryFailure("The same employee changed during directory pagination.")
        val merged = if (old == null) clean.groups else old.groups + clean.groups
        memberships += merged.size - (old?.groups?.size ?: 0)
        users[key] = clean.copy(groups=merged)
        checkSize()
    }

    fun pending(subject: String) {
        checkSubject(subject)
        if (subject in users || subject in departures) directoryFailure("Contradictory employee activation state.")
        pending.add(subject)
        checkSize()
    }

    fun departed(subject: String) {
        checkSubject(subject)
        if (users[subject]?.active == false) return // Both the corporate account and the HR roster confirm the same departure.
        if (subject in users || subject in pending) directoryFailure("Current staff and departed staff lists disagree.")
        departures.add(subject)
        checkSize()
    }

    private fun checkSubject(value: String) {
        if (value.isBlank() || value.length > 512 || value.any(Char::isISOControl)) directoryFailure("Invalid directory employee ID.")
    }

    private fun checkSize() {
        if (users.size + groups.size + pending.size + departures.size > MAX_DIRECTORY_ENTRIES ||
            memberships > 32 * MAX_DIRECTORY_ENTRIES) directoryFailure("Directory is too large; select a smaller managed subtree.")
    }

    fun snapshot(): DirectorySnapshot {
        val selected = config.mappedDepartmentIds ?: groups.keys
        val children = groups.values.groupBy { it.parentId }
        val queue = ArrayDeque(children[""].orEmpty())
        val closest = mutableMapOf<String,String>()
        val mapped = mutableListOf<DirectoryGroup>()
        while (queue.isNotEmpty()) {
            val group = queue.removeFirst()
            val ancestor = closest[group.parentId].orEmpty()
            val map = group.externalId in selected
            if (map) mapped.add(group.copy(parentId=ancestor))
            closest[group.externalId] = if (map) group.externalId else ancestor
            queue.addAll(children[group.externalId].orEmpty())
        }
        if (closest.size != groups.size) directoryFailure("Missing parent or cycle in the visible directory.")
        val people = users.values.map { person ->
            if (!groups.keys.containsAll(person.groups)) directoryFailure("An employee references an unread department.")
            val scope = if (person.scope != "default") person.scope else person.groups.minOrNull() ?: "default"
            person.copy(groups=person.groups.intersect(selected),scope=scope)
        }
        return DirectorySnapshot(people,mapped,groups.keys + "default",pending,departures,
            unreadMappedDepartments = selected - groups.keys)
    }
}
