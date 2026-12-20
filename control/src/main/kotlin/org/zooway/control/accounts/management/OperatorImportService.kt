package org.zooway.control.accounts.management

import org.zooway.common.access.operatorPermissions
import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.auth.PasswordHashClient
import org.zooway.control.accounts.idp.IdentityBindingManager
import org.zooway.control.accounts.idp.IdentityProviderQuery
import org.zooway.control.accounts.operator.ExistingOperator
import org.zooway.control.accounts.operator.OperatorAccountManager
import org.zooway.control.accounts.operator.OperatorQuery
import org.zooway.control.accounts.state.OperatorSystemQuery
import org.zooway.control.accounts.store.AccountQuery
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.OperatorAccountRepo
import org.zooway.control.accounts.store.PortalPassword
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.importMessage
import org.zooway.control.http.importReason
import org.zooway.control.http.conflict
import org.zooway.control.http.label
import org.zooway.control.http.operatorPasswordConflict
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
internal class OperatorImportService(
    private val changes: OperatorAccountManager,
    private val passwords: PasswordHashClient,
    private val providers: IdentityProviderQuery,
    private val bindings: IdentityBindingManager,
    private val security: OperatorSystemQuery,
    private val accounts: AccountQuery,
    private val operators: OperatorQuery,
    private val users: AccountRepo,
    private val grants: OperatorAccountRepo,
    private val audit: OperatorAuditRepo,
) {
    private data class Source(val provider: String, val subject: String, val username: String?)
    private class Input(val row: Int, val login: String, val scopes: Set<String>, val user: UUID?, val local: Boolean,
                        val display: String?, val password: String?, val portalPassword: String?, val source: Source?)
    private data class Target(val id: UUID, val portal: PortalPassword?, val operator: ExistingOperator?)
    private class Prepared(val input: Input, val original: Target, val newOperatorHash: String?, val newPortal: PortalPassword?)

    fun apply(actor: OperatorIdentity, rows: List<AccountImportRow>, dryRun: Boolean): AccountImportResult {
        security.requireSecurityActor(actor)
        val inputs = rows.map { indexed(it.index) { parse(it) } }
        val logins = HashSet<String>()
        val owners = HashSet<UUID>()
        val subjects = HashSet<Pair<String, String>>()
        for (input in inputs) {
            if (!logins.add(input.login) || (input.user != null && !owners.add(input.user)) ||
                (input.source != null && !subjects.add(input.source.provider to input.source.subject)))
                badInput(importMessage("duplicateOperator", input.row))
        }
        val prepared = inputs.map { indexed(it.row) { prepare(it,dryRun) } }
        return changes.change {
            security.requireSecurityActor(actor)
            val items = prepared.map { indexed(it.input.row) { applyRow(it, dryRun) } }
            if (!dryRun) audit.auditChange("operators.imported", "operator_import", "", summary =
                mapOf("rows" to rows.size, "changed" to items.count { it.changed }))
            AccountImportResult(dryRun, rows.size, items)
        }
    }

    private fun parse(row: AccountImportRow): Input {
        row.only("login","permissions","userId","localPasswordEnabled","password","portalPassword","displayName",
            "providerId","externalSubject","externalUsername","adminLoginApproved")
        val name = label(row.required("login"),80).lowercase()
        val scopes = row.names("permissions").orEmpty()
        if (scopes.isEmpty() || !operatorPermissions.containsAll(scopes)) badInput("Select at least one valid operator permission")
        val local = row.flag("localPasswordEnabled") ?: true
        val source = source(row)
        val password = row.text("password")
        if (!local && (password != null || source == null)) badInput("SSO-only operators require an approved external subject and no operator password")
        val display = row.text("displayName")?.let { if (it.isEmpty()) "" else label(it,120) }
        return Input(row.index,name,scopes,row.uuid("userId"),local,display,password,row.text("portalPassword"),source)
    }

    private fun source(row: AccountImportRow): Source? {
        val provider = row.text("providerId")
        val subject = row.text("externalSubject")
        val username = row.text("externalUsername")
        val approved = row.flag("adminLoginApproved") == true
        if (provider == null && subject == null && username == null && !approved) return null
        if (!approved || provider == null || subject == null) badInput("External admin binding requires providerId, externalSubject and explicit adminLoginApproved=true")
        providers.validateIdentity(subject, username.orEmpty())
        return Source(provider,subject,username)
    }

    private fun target(input: Input, newId: UUID, lock: Boolean): Target {
        val matches = operators.importMatches(input.login, input.user)
        val operator = matches.singleOrNull()
        if (matches.size > 1 || operator != null && (input.user != null && operator.id != input.user || operator.login != input.login))
            conflict("Operator login and the explicit userId belong to different accounts")
        val id = input.user ?: operator?.id
        if (id != null) {
            val portal = if (lock) users.lockPortalPassword(id) else accounts.portalPassword(id)
            return Target(id, portal, operator)
        }
        return Target(newId,null,null)
    }

    private fun prepare(input: Input, dryRun: Boolean): Prepared {
        val target = target(input,UuidV7.create(),false)
        if (target.operator != null) return Prepared(input,target,null,null)
        val password = input.password
        if (input.local && password == null) badInput("A new local operator requires a password")
        val portalPassword = input.portalPassword
        if (target.portal != null && portalPassword != null) badInput("An existing portal credential cannot be set via operator import")
        if (target.portal == null && input.local && portalPassword == null) badInput("Provide a separate portalPassword for a new local account")
        if (password != null && (password == portalPassword ||
                target.portal?.enabled == true && passwords.matchesPassword(password,target.portal.hash)))
            throw operatorPasswordConflict("password")
        val operatorHash = password?.let { passwords.importPassword(it,dryRun) }.orEmpty()
        val newPortal = if (target.portal == null)
            PortalPassword(portalPassword != null, portalPassword?.let { passwords.importPassword(it,dryRun) }.orEmpty())
        else null
        return Prepared(input,target,operatorHash,newPortal)
    }

    private fun applyRow(plan: Prepared, dryRun: Boolean): ImportedRow {
        val input = plan.input
        val owner = target(input,plan.original.id,true)
        val operator = owner.operator
        if (operator != null && (!operator.enabled || operator.scopes != input.scopes || operator.local != input.local ||
                (input.display != null && input.display != operator.display)))
            conflict("Use the explicit operator management operation to change an existing operator")
        if (operator == null && (plan.newOperatorHash == null || owner.portal != plan.original.portal || owner.id != plan.original.id))
            conflict("Portal identity or credentials changed; repeat the import")
        val source = input.source
        val username = source?.let { bindingChange(it,owner,input.user != null) }
        if (!dryRun && operator == null) {
            if (owner.portal == null) users.insertPortal(owner.id,input.login,checkNotNull(plan.newPortal),input.display.orEmpty())
            grants.insert(owner.id,input.login,checkNotNull(plan.newOperatorHash),input.scopes,input.local,input.display.orEmpty())
            changes.ensureDiagnostic(owner.id, operators.diagnosticSlot(owner.id))
        }
        if (!dryRun && source != null && username != null) bindings.bindAdmin(source.provider,source.subject,username,owner.id)
        return ImportedRow(input.row,"operator",owner.id,operator == null || username != null)
    }

    /** Null is an exact replay. An unclaimed external identity must never be attached to a known operator by login alone. */
    private fun bindingChange(source: Source, owner: Target, explicitOwner: Boolean): String? {
        providers.checkSource(source.provider,true)
        val old = providers.binding(source.provider,source.subject)
        if (old != null && old.user != owner.id) conflict("External subject is already bound to another account")
        val username = source.username ?: old?.username.orEmpty()
        if (old?.approved == true && username == old.username) return null
        if (owner.operator != null && !explicitOwner) conflict("Specify userId when approving or changing an existing operator binding")
        val different = providers.hasDifferentApproval(source.provider, owner.id, source.subject)
        if (different) conflict("This operator already has a different approved subject for this provider")
        return username
    }

    private inline fun <T> indexed(index: Int, action: () -> T): T = try {
        action()
    } catch (failure: ResponseStatusException) {
        throw ResponseStatusException(failure.statusCode, failure.importReason(index))
    }
}
