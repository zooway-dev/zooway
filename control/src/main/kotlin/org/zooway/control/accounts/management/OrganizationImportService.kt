package org.zooway.control.accounts.management

import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.Contacts
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.auth.PasswordHashClient
import org.zooway.control.accounts.idp.IdentityBinding
import org.zooway.control.accounts.idp.IdentityBindingManager
import org.zooway.control.accounts.idp.IdentityProviderQuery
import org.zooway.control.accounts.state.OperatorSystemQuery
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.forbidden
import org.zooway.control.http.label
import java.util.UUID
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service

// Resolve one row at a time so each child sees its parent's updated path in the same transaction.
internal fun applyTeams(query: OrganizationTeamQuery, teams: OrganizationTeamManager, rows: List<AccountImportRow>,
                        finance: Boolean, diagnostic: UUID): List<ImportedRow> {
    val pending = query.pending(rows)
    val results = mutableListOf<ImportedRow>()
    while (pending.isNotEmpty()) {
        val next = pending.values.firstOrNull { it.parent == null || it.parent !in pending }
            ?: conflict("The imported departments contain a cycle")
        results += teams.save(query.plan(next, finance, diagnostic))
        pending.remove(next.id)
    }
    return results
}

@Service
internal class OrganizationImportService(
    private val manager: AccountAdministrationManager,
    private val users: AccountRepo,
    private val passwords: PasswordHashClient,
    private val teamQuery: OrganizationTeamQuery,
    private val teams: OrganizationTeamManager,
    private val memberships: TeamMembershipManager,
    private val providers: IdentityProviderQuery,
    private val bindings: IdentityBindingManager,
    private val system: OperatorSystemQuery,
) {
    private data class Subject(val provider: String, val subject: String)
    private class UserRow(val row: AccountImportRow, val subject: Subject?, val login: String?, val exists: Boolean)
    private data class Member(val index: Int, val team: UUID, val user: UUID, val source: String, val remove: Boolean)

    fun apply(actor: OperatorIdentity, rows: List<AccountImportRow>, dryRun: Boolean): AccountImportResult {
        if (!actor.accounts) forbidden()
        val byType = rows.groupBy { row ->
            if (row.flag("adminLoginApproved") != null || row.flag("teamAdmin") != null) forbidden()
            row.required("type").also { if (it !in setOf("team", "user", "member")) badInput("Row ${row.index} has an unknown type") }
        }
        val profiles = userRows(byType["user"].orEmpty())
        val hashes = profiles.associate { user ->
            val password = user.row.text("password")
            val hash = if (user.exists || password == null) null else passwords.importPassword(password, dryRun)
            user.row.index to hash
        }
        return try {
            manager.importOrganization(dryRun, rows.size) {
                val (diagnosticTeam, finance) = system.organizationImportAccess(actor.userId, actor.epoch) ?: forbidden()
                val items = applyTeams(teamQuery, teams, byType["team"].orEmpty(), finance && "finance" in actor.permissions, diagnosticTeam).toMutableList()
                val owners = mutableSetOf<UUID>()
                profiles.forEach { items += saveUser(it, hashes[it.row.index], owners) }
                items += applyMembers(byType["member"].orEmpty(), diagnosticTeam)
                items
            }
        } catch (_: DuplicateKeyException) {
            conflict("Import conflicts with an existing department, sibling name, login or contact. Verify the explicit identity.")
        }
    }

    private fun subject(row: AccountImportRow): Subject? {
        val provider = row.text("providerId")
        val subject = row.text("externalSubject")
        if (provider == null && subject == null) return null
        return Subject(importIdentifier(provider, 128, "providerId"), importIdentifier(subject, 512, "externalSubject"))
    }

    private fun binding(key: Subject?) = key?.let { providers.binding(it.provider, it.subject) }

    private fun userId(row: AccountImportRow, key: Subject?, bound: IdentityBinding?): UUID? {
        val id = row.uuid("userId")
        if (id == UUID(0, 0) || id == null && key == null) badInput("Row ${row.index} requires userId or a provider and stable subject")
        if (bound != null && id != null && bound.user != id) conflict("Row ${row.index} identifies different users")
        return id ?: bound?.user
    }

    /** A batch has one profile instruction per owner, even when two different subjects resolve to that owner. */
    private fun userRows(rows: List<AccountImportRow>): List<UserRow> {
        val owners = mutableSetOf<UUID>()
        val logins = mutableSetOf<String>()
        val subjects = mutableSetOf<Subject>()
        return rows.map { row ->
            row.only("type", "userId", "login", "password", "displayName", "email", "phone", "providerId", "externalSubject", "externalUsername")
            val key = subject(row)
            if (key == null && row.text("externalUsername") != null) badInput("Row ${row.index} requires a provider and stable subject")
            val id = userId(row, key, binding(key))
            val login = row.text("login")?.let { label(it, 80).lowercase() }
            val currentLogin = id?.let(teamQuery::importLogin)
            val name = login ?: currentLogin?.lowercase()
            if ((id != null && !owners.add(id)) || (name != null && !logins.add(name)) || (key != null && !subjects.add(key)))
                badInput("Row ${row.index} repeats a user, login or external subject in this import")
            UserRow(row, key, login, currentLogin != null)
        }
    }

    private fun saveUser(input: UserRow, hash: String?, owners: MutableSet<UUID>): ImportedRow {
        val row = input.row
        val key = input.subject
        val bound = binding(key)
        val id = userId(row, key, bound) ?: UuidV7.create()
        // Another import may have bound a previously unseen subject while this batch prepared passwords.
        if (!owners.add(id)) badInput("Row ${row.index} repeats a user in this import")
        val old = users.lockImportProfile(id)
        if (old?.deleted == true) conflict("Row ${row.index} references a deleted user")
        val login = input.login ?: old?.login ?: badInput("Row ${row.index} requires login")
        if (old != null && login != old.login) conflict("Row ${row.index} cannot change an existing login")
        val contacts = Contacts(row.text("email"), row.text("phone"))
        val email = contacts.emailValue() ?: old?.email.orEmpty()
        val phone = contacts.phoneValue() ?: old?.phone.orEmpty()
        val display = row.text("displayName")?.let { if (it.isEmpty()) "" else label(it, 120) } ?: old?.display.orEmpty()
        val username = row.text("externalUsername") ?: bound?.username.orEmpty()
        val bind = key != null && (bound == null || bound.username != username)
        val changed = old == null || old.email != email || old.phone != phone || old.display != display
        if (old?.operator == true && (changed || bind) || bound?.approved == true && bind) forbidden()
        if (key != null && (!bind || old?.active == false)) providers.checkSource(key.provider, false)
        if (old?.active == false && bind) conflict("Row ${row.index} cannot change login bindings of a disabled user")
        if (old == null) {
            if (key == null && hash == null) badInput("Row ${row.index} requires a password for a new local user")
            users.createImported(id, login, hash, display, email, phone)
        } else if (changed) users.updateImported(id, display, email, phone)
        if (key != null && bind) bindings.bindPortal(key.provider, key.subject, username, id)
        return ImportedRow(row.index, "user", id, changed || bind)
    }

    private fun member(row: AccountImportRow, diagnostic: UUID): Member {
        row.only("type", "teamId", "externalSourceId", "externalDeptId", "userId", "providerId", "externalSubject", "sourceId", "remove")
        val team = teamQuery.memberTeam(row, diagnostic)
        val key = subject(row)
        if (key != null) providers.checkSource(key.provider, false)
        val bound = binding(key)
        val user = userId(row, key, bound) ?: badInput("Row ${row.index} references an unknown external identity")
        if (key != null && bound == null) conflict("Row ${row.index} references an unbound external identity")
        val source = importIdentifier(row.text("sourceId"), 128, "sourceId")
        if (source == "manual") badInput("Row ${row.index} requires an import source other than manual")
        return Member(row.index, team, user, source, row.flag("remove") == true)
    }

    private fun applyMembers(rows: List<AccountImportRow>, diagnostic: UUID): List<ImportedRow> {
        val members = rows.map { member(it, diagnostic) }
        val actions = mutableMapOf<Triple<UUID, UUID, String>, Boolean>()
        for (m in members) {
            val previous = actions.putIfAbsent(Triple(m.team, m.user, m.source), m.remove)
            if (previous != null && previous != m.remove) conflict("Row ${m.index} both grants and removes the same membership source")
        }
        // A source handoff within this transaction never ends membership: apply incoming sources before
        // withdrawals so a temporarily empty source set cannot revoke keys the user should keep.
        return members.sortedBy { it.remove }.map { m ->
            val changed = manager.importMember(m.source) { memberships.changeSource(m.team, m.user, m.source, m.remove) }
            ImportedRow(m.index, "member", m.user, changed)
        }
    }
}
