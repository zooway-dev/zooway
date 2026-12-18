package org.zooway.control.directory.sync

import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.idp.DirectoryResponseTooLarge
import org.zooway.control.accounts.idp.IdentityProviderQuery
import org.zooway.control.directory.DirectoryConfirmation
import org.zooway.control.directory.DirectoryLease
import org.zooway.control.directory.DirectoryRunKey
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.store.DirectorySourceQuery
import org.zooway.control.directory.store.DirectorySourceRepo
import org.zooway.control.http.conflict
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.web.ErrorResponse

@Service
internal class DirectoryRunService(
    private val manager: DirectorySourceManager,
    private val sources: DirectorySourceRepo,
    private val query: DirectorySourceQuery,
    private val providers: IdentityProviderQuery,
    private val history: DirectoryHistoryManager,
) {
    private val owner = UuidV7.create().toString()

    fun claim(id: String, mode: String, actor: OperatorIdentity?): DirectoryLease = manager.claim(id, owner) { source ->
        if (actor != null) query.requireSecurityActor(actor)
        if (!source.enabled || source.kind == "scim") conflict("Enable a pull-based directory source before starting a full run.")
        if (!sources.available(id, mode)) conflict("Another run owns the directory source or the schedule is not due.")
        history.interrupt(id)
        history.begin(source, mode, "snapshot")
    }

    fun renew(run: DirectoryLease) = sources.renew(run)

    fun checkAuthority(source: DirectorySource) = source.verifyAuthority(providers.provider(source.providerId))

    fun preview(run: DirectoryLease, actor: OperatorIdentity?, plan: () -> DirectoryDiff): DirectoryDiff? = manager.preview {
        if (actor != null) query.requireSecurityActor(actor)
        checkAuthority(run.source)
        plan()
    }

    fun publish(run: DirectoryLease, actor: OperatorIdentity?, dryRun: Boolean, grants: Set<String>?,
                approval: DirectoryConfirmation?, evaluate: ((DirectoryDiff) -> Unit) -> DirectoryDiff) = manager.publish(run, dryRun) {
        if (actor != null) query.requireSecurityActor(actor)
        val diff = evaluate { planned ->
            if (approval != null) history.confirm(run.source,approval,planned.digest,run.key.id)
        }
        val blocked = diff.tripped && approval == null
        if (!blocked && !dryRun && grants != null && grants != run.source.observedGrants)
            sources.observeGrants(run.source.id, grants)
        // A final clock check rolls back the business writes too if the local transaction outlasted the lease.
        sources.renew(run)
        history.finish(run.key,if (blocked) "tripped_guardrail" else "succeeded",200,diff.stats,diff.digest,
            mapOf("missing_candidates" to diff.missingCandidates,"unowned_disable_candidates" to diff.unownedDisableCandidates,
                "membership_candidates" to diff.membershipCandidates,"missing_scopes" to diff.missingScopes,
                "removed_grants" to diff.removedGrants,"confirmedPreview" to approval?.runId))
    }

    fun cleanup(run: DirectoryLease, failure: Exception) = manager.cleanup(run) { failed(run.key, failure) }

    fun reserveScimObject(source: String) = sources.reserveScimObject(source)

    fun releaseScimObject(source: String) = sources.releaseScimObject(source)

    fun <T> scim(source: DirectorySource, operation: String, block: () -> T): T = manager.scim(source, {
        val key = history.begin(source,"scim",operation)
        val result = block()
        history.finish(key,"succeeded",when (operation.substringAfterLast('.')) {
            "create" -> 201; "delete" -> 204; else -> 200
        },mapOf("operations" to 1))
        result
    }) { failure -> failed(history.begin(source,"scim",operation),failure) }

    private fun failed(key: DirectoryRunKey, failure: Exception) {
        val code = when (failure) {
            is ErrorResponse -> failure.statusCode.value()
            is DataIntegrityViolationException -> 409
            else -> 500
        }
        // LDAP SDK/driver exceptions can include a DN, credentials or an input record. Persist only a safe category.
        val reason = when (code) {
            400 -> "Invalid directory data or operation."
            401, 403 -> "Directory operation was not authorized."
            404 -> "Directory object was not found."
            409 -> "Directory state, lease, preview or identity conflicts."
            502, 503, 504 -> "Directory read failed or returned an incomplete result."
            else -> "Directory synchronization failed."
        }
        history.finish(key,"failed",code,reason=if (failure is DirectoryResponseTooLarge) requireNotNull(failure.reason) else reason)
    }
}
