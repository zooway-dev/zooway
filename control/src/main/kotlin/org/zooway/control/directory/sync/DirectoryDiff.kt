package org.zooway.control.directory.sync

import com.fasterxml.jackson.annotation.JsonInclude
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.directory.DirectoryGroup
import org.zooway.control.directory.DirectoryObject
import org.zooway.control.directory.DirectoryOwnerState
import org.zooway.control.directory.DirectoryPerson
import org.zooway.control.directory.DirectorySnapshot
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.MAX_DIRECTORY_ENTRIES
import org.zooway.control.directory.connector.cloudDirectoryKinds
import org.zooway.control.http.badInput
import java.math.BigDecimal
import tools.jackson.databind.ObjectMapper

/** Stable directory references only. Never include login names, profiles, permission sets or raw grant keys in history. */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
internal data class DirectoryImpact(val kind: String, val action: String, val subject: String,
    val department: String = "", val before: String = "", val after: String = "",
    val otherSources: List<String> = emptyList(), val review: Boolean = false)

internal data class MissingCandidate(val scope: String, val subject: String)
internal data class MembershipCandidate(val subject: String, val department: String)
internal data class DirectoryDiff(val stats: Map<String,Int>, val missingCandidates: List<MissingCandidate>, val tripped: Boolean,
    val digest: String, val unownedDisableCandidates: List<MissingCandidate> = emptyList(),
    val membershipCandidates: List<MembershipCandidate> = emptyList(), val missingScopes: List<String> = emptyList(),
    val removedGrants: List<String> = emptyList(), val changes: List<DirectoryImpact> = emptyList())

/** A former-employee roster supplies IDs, not profiles. It can retire only people previously owned by this source.
 * Optional vendor fields can disappear with field permissions; retain the last known value in that case. */
internal fun DirectorySnapshot.withPreviousCloudUsers(source: DirectorySource, people: List<DirectoryObject>,
    boundInactive: Set<String>): DirectorySnapshot {
    if (source.kind !in cloudDirectoryKinds) return this
    val previous = people.associate { it.externalId to it.person() }
    val profiled = users.filter { it.active || it.subject in previous || it.subject in boundInactive }.map { user ->
        val old = previous[user.subject]
        if (old == null) user else user.copy(email=user.email.ifEmpty { old.email },displayName=user.displayName.ifEmpty { old.displayName })
    }
    val leavers = departedSubjects.mapNotNull { previous[it] }.map {
        it.copy(active=false,groups=emptySet(),scope=it.scope.takeIf(scopes::contains) ?: "default")
    }
    return copy(users=profiled + leavers)
}

internal fun DirectoryPerson.effectiveMemberships(owner: DirectoryOwnerState?, old: DirectoryPerson?,
    missingGroups: Set<String>, uncertain: Collection<String>, confirmed: Boolean): DirectoryPerson {
    if (!active || owner?.active == false) return copy(groups=emptySet())
    if (confirmed || old == null || missingGroups.isEmpty() && uncertain.isEmpty()) return this
    return copy(groups=groups + old.groups.intersect(missingGroups) + uncertain)
}

/** Validate the complete upstream view before any writes. Parent-before-child order also detects cycles. */
internal fun DirectorySnapshot.orderedGroups(): List<DirectoryGroup> {
    if (users.size + groups.size > MAX_DIRECTORY_ENTRIES || users.distinctBy { it.subject }.size != users.size ||
        groups.distinctBy { it.externalId }.size != groups.size) badInput("Directory snapshot is too large or contains duplicate IDs")
    val ids = groups.map { it.externalId }.toSet()
    if (groups.any { it.parentId.isNotEmpty() && it.parentId !in ids || it.scope !in scopes } ||
        users.any { it.scope !in scopes || !ids.containsAll(it.groups) }) badInput("Directory snapshot contains an unknown scope, group or parent")
    val children = groups.sortedBy { it.externalId }.groupBy { it.parentId }
    val queue = ArrayDeque(children[""].orEmpty())
    val ordered = ArrayList<DirectoryGroup>(groups.size)
    while (queue.isNotEmpty()) {
        val group = queue.removeFirst()
        ordered.add(group)
        queue.addAll(children[group.externalId].orEmpty())
    }
    if (ordered.size != groups.size) badInput("Directory departments contain a cycle")
    return ordered
}

internal fun directoryDiff(source: DirectorySource, snapshot: DirectorySnapshot, people: List<DirectoryObject>,
                           departments: List<DirectoryObject>, owners: Map<String,DirectoryOwnerState>,
                           unowned: Map<String,String>, json: ObjectMapper, confirmed: Boolean = false): DirectoryDiff {
    val missingScopes = ((people + departments).mapTo(mutableSetOf()) { it.scope } - snapshot.scopes).sorted()
    // A wider department grant proves the former department's entire roster is still readable.
    // A personal or tag grant has no comparable roster proof, even when the new grant includes the root.
    val removedGrants = snapshot.scopeGrants?.let { grants ->
        (source.observedGrants - grants).filterNot { it.startsWith("department:") &&
            it.removePrefix("department:") in snapshot.verifiedMembershipScopes.orEmpty() }.sorted()
    }.orEmpty()
    val previous = people.associate { it.externalId to it.person() }
    val oldGroups = departments.associate { it.externalId to it.group() }
    val next = snapshot.users.associateBy { it.subject }
    val active = previous.values.filter { it.active && owners[it.subject]?.active == true }
    val affected = active.filter { next[it.subject]?.active != true && it.subject !in snapshot.pendingSubjects }
    val missing = previous.values.filter { it.subject !in next && it.subject !in snapshot.pendingSubjects }.sortedBy { it.subject }.map { MissingCandidate(it.scope, it.subject) }
    val uncertain = snapshot.verifiedMembershipScopes?.let { verified ->
        snapshot.users.filter { it.active }.flatMap { person ->
            (previous[person.subject]?.groups.orEmpty() - person.groups - verified).map { MembershipCandidate(person.subject,it) }
        }.sortedWith(compareBy({ it.subject },{ it.department }))
    }.orEmpty()
    val pending = unowned.keys.sorted().map { MissingCandidate(next.getValue(it).scope,it) }
    val byScope = active.groupingBy { it.scope }.eachCount()
    val affectedScopes = affected.groupingBy { it.scope }.eachCount()
    fun trips(count: Int, baseline: Int): Boolean = count > 0 && (count >= source.maxDisableMinCount ||
        BigDecimal.valueOf(count.toLong()) >= source.maxDisableRatio * BigDecimal.valueOf(baseline.toLong()))
    val tripped = missingScopes.isNotEmpty() || removedGrants.isNotEmpty() || source.authoritative && (trips(affected.size, active.size) ||
        affectedScopes.any { (scope, count) -> trips(count, byScope.getValue(scope)) })
    val missingGroups = oldGroups.keys - snapshot.groups.map { it.externalId }.toSet()
    val retained = uncertain.groupBy({ it.subject },{ it.department })
    val stats = mapOf("previousActive" to active.size, "usersCreated" to next.keys.count { it !in previous },
        "usersChanged" to snapshot.users.count { user ->
            val old = previous[user.subject]
            old != null && user.effectiveMemberships(owners[user.subject],old,missingGroups,retained[user.subject].orEmpty(),confirmed) != old
        },
        "explicitDisabled" to affected.count { it.subject in next }, "missingCandidates" to missing.size, "unownedDisableCandidates" to pending.size,
        "unactivated" to snapshot.pendingSubjects.size, "membershipCandidates" to uncertain.size,
        "groupsCreated" to snapshot.groups.count { it.externalId !in oldGroups },
        "groupsChanged" to snapshot.groups.count { it.externalId in oldGroups && oldGroups[it.externalId] != it },
        "groupsMissing" to missingGroups.size, "missingScopes" to missingScopes.size, "removedGrants" to removedGrants.size)
    // The confirmed preview binds the complete input and the original IDs/payloads; input order is irrelevant.
    val baseline = (people + departments).sortedWith(compareBy({ it.type }, { it.externalId })).map {
        listOf(it.type, it.externalId, it.id, it.awaitingDisableReview,
            if (it.type == "user") it.person().let { p -> p.copy(groups=p.groups.toSortedSet()) } else it.group())
    }
    val canonical = mutableListOf<Any?>(source.id, source.version, source.authoritative, source.maxDisableRatio, source.maxDisableMinCount,
        baseline, owners.toSortedMap(), unowned.toSortedMap(), snapshot.scopes.sorted(), snapshot.groups.sortedBy { it.externalId },
        snapshot.users.sortedBy { it.subject }.map { it.copy(groups=it.groups.toSortedSet()) })
    if (source.kind in cloudDirectoryKinds) canonical.addAll(listOf(source.observedGrants.sorted(),snapshot.pendingSubjects.sorted(),
        snapshot.verifiedMembershipScopes?.sorted(), snapshot.scopeGrants?.sorted(), uncertain))
    if (missingScopes.isNotEmpty() || removedGrants.isNotEmpty()) canonical.addAll(listOf(missingScopes,removedGrants))
    return DirectoryDiff(stats, missing, tripped, credentialDigest(json.writeValueAsString(canonical)),
        pending, uncertain, missingScopes, removedGrants)
}
