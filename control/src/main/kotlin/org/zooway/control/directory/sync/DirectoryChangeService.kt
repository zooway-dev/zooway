package org.zooway.control.directory.sync

import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.Contacts
import org.zooway.control.accounts.idp.IdentityBindingManager
import org.zooway.control.accounts.idp.IdentityProviderQuery
import org.zooway.control.accounts.management.OrganizationTeamManager
import org.zooway.control.accounts.management.OrganizationTeamQuery
import org.zooway.control.accounts.management.TeamMembershipManager
import org.zooway.control.accounts.management.directorySourceKey
import org.zooway.control.accounts.management.importIdentifier
import org.zooway.control.accounts.operator.OperatorQuery
import org.zooway.control.accounts.recovery.UserLifecycleManager
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.directory.DirectoryGroup
import org.zooway.control.directory.DirectoryObject
import org.zooway.control.directory.DirectoryPerson
import org.zooway.control.directory.DirectorySnapshot
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.LOCAL_SCIM_ID
import org.zooway.control.directory.connector.cloudDirectoryKinds
import org.zooway.control.directory.store.DirectoryObjectQuery
import org.zooway.control.directory.store.DirectoryObjectRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.label
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/** Both full runs and SCIM call these operations inside their fenced source transaction.
 * Lock order across Controls: source, operator system state, provider, account user, team member. */
@Service
internal class DirectoryChangeService(
    private val objects: DirectoryObjectQuery,
    private val mappings: DirectoryObjectRepo,
    private val accounts: AccountRepo,
    private val providers: IdentityProviderQuery,
    private val bindings: IdentityBindingManager,
    private val lifecycle: UserLifecycleManager,
    private val operators: OperatorQuery,
    private val teamQuery: OrganizationTeamQuery,
    private val teams: OrganizationTeamManager,
    private val memberships: TeamMembershipManager,
    private val json: ObjectMapper,
) {
    private data class Owner(val id: UUID, val created: Boolean = false)

    private fun unownedDisables(source: DirectorySource, snapshot: DirectorySnapshot, people: List<DirectoryObject>): Map<String,String> {
        if (!source.authoritative) return emptyMap()
        val owned = people.filterNot { it.awaitingDisableReview }.mapTo(mutableSetOf()) { it.externalId }
        val subjects = snapshot.users.filter { !it.active && it.subject !in owned &&
            (source.kind != "scim" || !it.subject.startsWith(LOCAL_SCIM_ID)) }.map { it.subject }.toSet()
        return objects.existingOwners(source.providerId,subjects)
    }

    fun plan(source: DirectorySource, input: DirectorySnapshot): DirectoryDiff {
        objects.checkMappedDepartments(source.id,input.unreadMappedDepartments)
        val people = objects.all(source.id,"user")
        val unowned = unownedDisables(source,input,people)
        val snapshot = input.withPreviousCloudUsers(source,people,unowned.keys)
        snapshot.orderedGroups()
        return directoryDiff(source, snapshot, people, objects.all(source.id,"group"), objects.ownerStates(source),
            unowned,json)
    }

    fun apply(source: DirectorySource, input: DirectorySnapshot, confirmMissing: Boolean = false,
              beforeApply: (DirectoryDiff) -> Unit = {}): DirectoryDiff {
        objects.checkMappedDepartments(source.id,input.unreadMappedDepartments)
        val groups = objects.all(source.id, "group")
        val people = objects.all(source.id, "user")
        val unowned = unownedDisables(source,input,people)
        val snapshot = input.withPreviousCloudUsers(source,people,unowned.keys)
        val order = snapshot.orderedGroups()
        val owners = objects.ownerStates(source)
        val diff = directoryDiff(source, snapshot, people, groups, owners, unowned,json,confirmMissing)
        beforeApply(diff)
        if (diff.tripped && !confirmMissing) return diff
        val missingGroups = groups.map { it.externalId }.toSet() - order.map { it.externalId }.toSet()
        val old = people.associateBy { it.externalId }
        val previousGroups = groups.associate { it.externalId to it.group() }
        val uncertain = diff.membershipCandidates.groupBy({ it.subject },{ it.department })
        order.filter { previousGroups[it.externalId] != it }.forEach { upsertGroup(source, it) }
        for (person in snapshot.users) {
            // Losing the whole OU from the visible tree is not evidence that a member left it.
            val previous = old[person.subject]?.person()
            val wanted = person.effectiveMemberships(owners[person.subject],previous,missingGroups,uncertain[person.subject].orEmpty(),confirmMissing)
            val mustDisable = !person.active && source.authoritative && owners[person.subject]?.active == true &&
                (person.subject !in unowned || confirmMissing)
            if (wanted != previous || mustDisable)
                writeUser(source, wanted, explicitDisable=true, approvedDisable=confirmMissing && person.subject in unowned)
        }
        if (confirmMissing) {
            diff.missingCandidates.forEach { deleteUser(source, it.subject) }
            // Teams and financial history survive. Only the source's mappings and grants are retired.
            missingGroups.forEach { removeGroup(source, it) }
            mappings.clearRetiredScopes(source.id,diff.missingScopes)
        }
        return diff
    }

    private fun save(source: String, type: String, external: String, scope: String, id: UUID, payload: Any) {
        if (!mappings.save(source,type,external,scope,id,payload) && objects.byExternal(source,type,external)?.id != id)
            conflict("The directory object already has a different owner")
    }

    fun upsertGroup(source: DirectorySource, group: DirectoryGroup, managesParent: Boolean = true): UUID {
        importIdentifier(group.externalId, 256, "group ID")
        importIdentifier(group.scope, 512, "scope")
        val name = label(group.name, 120)
        val parent = if (!managesParent || group.parentId.isEmpty()) UUID(0,0) else groupId(source.id, group.parentId)
        val previous = objects.byExternal(source.id,"group",group.externalId)?.group()
        val update = teamQuery.directoryGroup(source.providerId, group.externalId, name, parent,
            previous?.name, previous?.parentId, managesParent)
        val id = teams.save(update).id
        // Keep each source's observed values as its next comparison base, including on membership-only writes.
        save(source.id,"group",group.externalId,group.scope,id,group.copy(name=name))
        return id
    }

    fun upsertUser(source: DirectorySource, person: DirectoryPerson, explicitDisable: Boolean = true,
                   profileFields: Set<String>? = null): UUID =
        writeUser(source, person, explicitDisable, approvedDisable=false, scimCommand=source.kind == "scim", profileFields=profileFields)

    private fun writeUser(source: DirectorySource, person: DirectoryPerson, explicitDisable: Boolean, approvedDisable: Boolean,
                          scimCommand: Boolean = false, profileFields: Set<String>? = null): UUID {
        providers.validateIdentity(person.subject, person.username)
        importIdentifier(person.scope, 512, "scope")
        val name = label(person.username,254)
        val email = Contacts(person.email).emailValue().orEmpty()
        val display = if (person.displayName.isBlank()) "" else label(person.displayName,120)
        val old = objects.byExternal(source.id,"user",person.subject)
        val withBinding = source.kind != "scim" || !person.subject.startsWith(LOCAL_SCIM_ID)
        val known = old?.id ?: objects.previousOwner(source.id,"user",person.subject)
        val owner = owner(source, person, name, email, display, withBinding, known)
        val id = owner.id
        val status = accounts.lockStatus(id)
        // The first record for an existing login may be an inactive entry from a different feed.
        // It has no previous active membership in this source's safety denominator.
        val awaiting = source.authoritative && !person.active && !owner.created && (old == null || old.awaitingDisableReview) && !approvedDisable
        if (awaiting && scimCommand && explicitDisable && status == "active")
            conflict("This active account has not been managed by this SCIM source. Verify ownership before disabling it.")
        val disabling = explicitDisable && !person.active && status == "active" && source.authoritative && !awaiting
        if (disabling)
            disableFromDirectory(id, source.id)
        // A restored local account can receive an explicit SCIM profile edit while the source still
        // records active=false. A status-only command or a repeated inactive snapshot has no such edit.
        val profileEdit = person.active || (scimCommand && old != null && !old.awaitingDisableReview)
        if (status == "active" && !disabling && profileEdit) {
            val fromCloud = source.kind in cloudDirectoryKinds
            updateProfile(id, email.takeUnless { fromCloud && it.isEmpty() }?.takeIf { profileFields == null || "email" in profileFields },
                display.takeUnless { fromCloud && it.isEmpty() }?.takeIf { profileFields == null || "displayName" in profileFields })
        }
        val desired = if (status == "active" && person.active) person.groups else emptySet()
        changeMemberships(source.id, id, old?.person()?.groups.orEmpty(), desired)
        val saved = person.copy(username=name,displayName=display,email=email,groups=desired.toSortedSet())
        val payload: Any = if (awaiting) json.valueToTree<ObjectNode>(saved).put("awaitingDisableReview",true) else saved
        save(source.id,"user",person.subject,person.scope,id,payload)
        return id
    }

    private fun owner(source: DirectorySource, person: DirectoryPerson, name: String, email: String, display: String,
                      withBinding: Boolean, known: UUID?): Owner {
        val binding = if (withBinding) providers.binding(source.providerId,person.subject) else null
        if (binding != null) {
            if (known != null && known != binding.user) conflict("The directory and provider bindings identify different owners")
            return Owner(binding.user)
        }
        if (withBinding && objects.revoked(source.providerId, person.subject))
            conflict("A revoked login binding requires administrator review")
        if (known != null) {
            if (withBinding) conflict("The directory user's original identity binding is missing")
            return Owner(known)
        }
        val id = UuidV7.create()
        if (!accounts.createExternal(id, name.lowercase(), email, display)) {
            if (withBinding) providers.binding(source.providerId,person.subject)?.let { return Owner(it.user) }
            conflict("An existing login or email needs administrator review")
        }
        if (withBinding) bindings.bindPortal(source.providerId,person.subject,name,id,directoryProvisioning=true)
        return Owner(id,true)
    }

    private fun updateProfile(user: UUID, email: String?, display: String?) {
        // Operator profile and login credentials remain managed by the security administrator.
        if (email == null && display == null) return
        if (objects.operator(user)) return
        if (!email.isNullOrEmpty() && objects.emailTaken(user, email))
            conflict("An existing login or email needs administrator review")
        accounts.updateDirectoryProfile(user, email, display)
    }

    private fun groupId(source: String, external: String): UUID =
        objects.groupId(source, external) ?: badInput("Unknown portal department in this directory source")

    private fun changeMemberships(source: String, user: UUID, old: Set<String>, next: Set<String>) {
        val key = directorySourceKey(source)
        for (id in (next - old).sorted()) {
            // We have no ownership record for this grant. A pre-existing active row belongs to a legacy import.
            if (!memberships.grant(groupId(source,id),user,key).changed)
                conflict("An existing imported membership uses this directory source key. Verify its ownership.")
        }
        for (id in (old - next).sorted()) memberships.remove(groupId(source,id),user,key)
    }

    // Both callers have locked the active owner after the source, operator state and provider.
    private fun disableFromDirectory(user: UUID, source: String) {
        lifecycle.disable(user, "directory:$source", operators::retainLocalSecurity)
    }

    fun deleteUser(source: DirectorySource, subject: String) {
        val old = objects.byExternal(source.id,"user",subject) ?: missing()
        val status = accounts.lockStatus(old.id)
        if (source.authoritative && !old.awaitingDisableReview && status == "active") disableFromDirectory(old.id, source.id)
        changeMemberships(source.id, old.id, old.person().groups, emptySet())
        mappings.retire(source.id,"user",subject)
    }

    fun groupMembers(source: DirectorySource, externalId: String, subjects: Set<String>) {
        groupId(source.id,externalId)
        val current = objects.members(source.id,externalId).associateBy { it.externalId }
        val requested = subjects - current.keys
        val added = objects.byExternals(source.id,"user",requested)
        if (added.size != requested.size) badInput("Unknown member of this directory source")
        for (record in added) {
            val person = record.person()
            if (!person.active || accounts.lockStatus(record.id) != "active") conflict("A disabled directory user cannot join a team")
            val next = person.groups + externalId
            changeMemberships(source.id, record.id, person.groups, next)
            save(source.id,"user",person.subject,person.scope,record.id,person.copy(groups=next.toSortedSet()))
        }
        for (id in current.keys - subjects) {
            val record = current.getValue(id)
            val person = record.person()
            val next = person.groups - externalId
            changeMemberships(source.id, record.id, person.groups, next)
            save(source.id,"user",person.subject,person.scope,record.id,person.copy(groups=next.toSortedSet()))
        }
    }

    fun deleteGroup(source: DirectorySource, externalId: String) {
        if (objects.hasChildren(source.id,externalId)) conflict("Move child departments before removing their parent")
        removeGroup(source, externalId)
    }

    private fun removeGroup(source: DirectorySource, externalId: String) {
        groupMembers(source,externalId,emptySet())
        mappings.retire(source.id,"group",externalId)
    }
}
