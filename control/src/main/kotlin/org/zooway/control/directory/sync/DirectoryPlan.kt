package org.zooway.control.directory.sync

import org.zooway.control.accounts.management.directorySourceKey
import org.zooway.control.accounts.management.isDirectorySourceKey
import org.zooway.control.directory.DirectoryGrantState
import org.zooway.control.directory.DirectoryGroup
import org.zooway.control.directory.DirectoryObject
import org.zooway.control.directory.DirectoryOwnerState
import org.zooway.control.directory.DirectoryPerson
import org.zooway.control.directory.DirectorySource

internal fun DirectoryObject.disablesOwner(source: DirectorySource, active: Boolean) =
    source.authoritative && !awaitingDisableReview && active

internal data class DirectoryUserEdit(val old: DirectoryPerson?, val ordinary: DirectoryPerson,
    val confirmed: DirectoryPerson, val disable: Boolean, val reviewDisable: Boolean) {
    fun write(includePending: Boolean): DirectoryPerson? {
        val wanted = if (includePending) confirmed else ordinary
        return wanted.takeIf { it != old || disable && (includePending || !reviewDisable) }
    }
}

internal data class DirectoryPlan(val diff: DirectoryDiff, val edits: List<DirectoryGroup>,
    val departments: Map<String,DirectoryGroup>, val removed: Set<String>, val people: List<DirectoryUserEdit>,
    val absent: List<DirectoryObject>, val pendingLosses: Map<String,Set<String>>) {
    val affectedSubjects: Set<String> get() = buildSet {
        people.forEach { add(it.confirmed.subject) }
        absent.forEach { add(it.externalId) }
        addAll(pendingLosses.keys)
    }
}

/** Preview and apply use these same targets. A disappearing OU alone does not prove that someone left. */
internal fun directoryPlan(source: DirectorySource, order: List<DirectoryGroup>, people: List<DirectoryPerson>,
    previous: Map<String,DirectoryObject>, groups: List<DirectoryObject>, owners: Map<String,DirectoryOwnerState>,
    diff: DirectoryDiff): DirectoryPlan {
    val departments = groups.associate { it.externalId to it.group() }
    val removed = departments.keys - order.map { it.externalId }.toSet()
    val uncertain = diff.membershipCandidates.groupBy({ it.subject },{ it.department })
    val unowned = diff.unownedDisableCandidates.mapTo(mutableSetOf()) { it.subject }
    val edits = people.mapNotNull { person ->
        val old = previous[person.subject]?.person()
        val owner = owners[person.subject]
        fun desired(confirmed: Boolean) = person.effectiveMemberships(owner,old,removed,uncertain[person.subject].orEmpty(),confirmed)
        val edit = DirectoryUserEdit(old,desired(false),desired(true),
            !person.active && source.authoritative && owner?.active != false,person.subject in unowned)
        edit.takeIf { it.write(true) != null || it.write(false) != null }
    }
    val absent = diff.missingCandidates.map { previous.getValue(it.subject) }
    // Pending employees keep their accounts and mappings. Retiring an entire department still
    // withdraws its grants via removeGroup, even for employees left out of this snapshot.
    val pendingLosses = mutableMapOf<String,Set<String>>()
    if (removed.isNotEmpty()) {
        val seen = people.mapTo(mutableSetOf()) { it.subject }
        absent.forEach { seen.add(it.externalId) }
        for ((id, record) in previous) {
            if (id in seen) continue
            val lost = record.person().groups.intersect(removed)
            if (lost.isNotEmpty()) pendingLosses[id] = lost
        }
    }
    return DirectoryPlan(diff,order.filter { departments[it.externalId] != it },departments,removed,edits,absent,pendingLosses)
}

internal fun DirectoryPlan.impacts(source: DirectorySource, owners: Map<String,DirectoryOwnerState>,
    grants: List<DirectoryGrantState>, linked: Set<String>, scopes: Set<String>?): List<DirectoryImpact> {
    val rows = mutableListOf<DirectoryImpact>()
    val byOwner = grants.groupBy { it.user }
    val key = directorySourceKey(source.id)
    for (group in edits) {
        val old = departments[group.externalId]
        val id = group.externalId
        if (old == null) {
            rows += DirectoryImpact("department",if (id in linked) "link" else "create",id,group.parentId,after=group.name)
            continue
        }
        if (old.name != group.name) rows += DirectoryImpact("department","rename",id,before=old.name,after=group.name)
        if (old.parentId != group.parentId) rows += DirectoryImpact("department","move",id,before=old.parentId,after=group.parentId)
        if (old.scope != group.scope) rows += DirectoryImpact("department","scope",id,before=old.scope,after=group.scope)
    }
    removed.forEach { rows += DirectoryImpact("department","retire",it,review=true) }
    diff.missingScopes.forEach { rows += DirectoryImpact("department","scopeRetired",it,review=true) }
    if (scopes != null) {
        val review = diff.removedGrants.toSet()
        for (id in (scopes - source.observedGrants).sorted()) rows += DirectoryImpact("grant","scopeAdded",id)
        for (id in (source.observedGrants - scopes).sorted()) rows += DirectoryImpact("grant","scopeRemoved",id,review=id in review)
    }
    for (edit in people) {
        val person = edit.confirmed
        val id = person.subject
        val owner = owners[id]
        val old = edit.old
        if (old == null) rows += DirectoryImpact("person",if (owner == null) "create" else "link",id)
        else if (old.copy(groups=person.groups,scope=person.scope) != person) rows += DirectoryImpact("person","update",id)
        if (old != null && old.scope != person.scope)
            rows += DirectoryImpact("person","scope",id,before=old.scope,after=person.scope)
        val previous = old?.groups.orEmpty()
        val added = person.groups - previous
        val lost = previous - person.groups
        if (added.isNotEmpty() && lost.isNotEmpty()) rows += DirectoryImpact("person","transfer",id,
            before=lost.sorted().joinToString(", "),after=added.sorted().joinToString(", "),
            review=lost.any { it in edit.ordinary.groups })
        rows.accessChanges(id,key,owner,byOwner[owner?.id].orEmpty(),added,lost,
            edit.ordinary.groups - person.groups,edit.disable,edit.reviewDisable)
    }
    for (record in absent) {
        val id = record.externalId
        val owner = owners[id]
        rows += DirectoryImpact("person","retire",id,review=true)
        val lost = record.person().groups
        rows.accessChanges(id,key,owner,byOwner[owner?.id].orEmpty(),emptySet(),lost,lost,
            record.disablesOwner(source,owner?.active == true),true)
    }
    for ((id,lost) in pendingLosses) {
        val owner = owners[id]
        rows.accessChanges(id,key,owner,byOwner[owner?.id].orEmpty(),emptySet(),lost,lost,false,false)
    }
    return rows
}

private fun MutableList<DirectoryImpact>.accessChanges(id: String, key: String, owner: DirectoryOwnerState?,
    grants: List<DirectoryGrantState>, added: Set<String>, lost: Set<String>, pending: Set<String>,
    disable: Boolean, reviewDisable: Boolean) {
    if (disable) {
        add(DirectoryImpact("person","disable",id,review=reviewDisable))
        if (owner?.operator == true) add(DirectoryImpact("admin","operatorDisabled",id,review=reviewDisable))
    }
    val current = grants.associateBy { it.department }
    for (department in (added + lost).sorted()) {
        val membership = current[department]
        val sources = membership?.sources.orEmpty()
        val others = sources.filterNot { it == key }.map { source ->
            when {
                source == "manual" -> "manual"
                isDirectorySourceKey(source) -> "directory"
                else -> "import"
            }
        }.distinct().sorted()
        val action = when {
            department in added -> if (membership == null) "join" else "grant"
            key !in sources -> continue
            others.isNotEmpty() -> "retained"
            else -> "leave"
        }
        add(DirectoryImpact("grant",action,id,department,otherSources=others,review=department in pending))
        if (membership?.admin == true && (action == "leave" || !disable))
            add(DirectoryImpact("admin",if (action == "leave") "remove" else "keep",id,department,
                otherSources=others,review=department in pending))
    }
    if (!disable) return
    for (grant in grants) {
        if (!grant.admin || grant.department in lost && grant.sources == listOf(key)) continue
        add(DirectoryImpact("admin","unavailable",id,grant.department.ifEmpty { grant.team.toString() },review=reviewDisable))
    }
}
