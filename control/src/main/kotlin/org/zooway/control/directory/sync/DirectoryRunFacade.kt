package org.zooway.control.directory.sync

import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.directory.DirectoryConfirmation
import org.zooway.control.directory.DirectoryRunRequest
import org.zooway.control.directory.connector.CloudDirectory
import org.zooway.control.directory.connector.DirectoryHttpService
import org.zooway.control.directory.directoryFailure
import org.zooway.control.directory.store.DirectoryHistoryQuery
import org.zooway.control.directory.store.DirectorySourceQuery
import org.zooway.control.http.badInput
import org.zooway.control.http.validationMessage
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class DirectoryRunFacade(
    private val runs: DirectoryRunService,
    private val changes: DirectoryChangeService,
    private val directory: LdapDirectoryService,
    private val http: DirectoryHttpService,
    cloud: List<CloudDirectory>,
    private val sources: DirectorySourceQuery,
    private val historyQuery: DirectoryHistoryQuery,
) {
    private val vendors = cloud.associateBy { it.kind }

    fun manual(actor: OperatorIdentity, id: String, request: DirectoryRunRequest): Map<String,Any?> {
        if (request.forceConfirm != null && request.expectedPreview != null)
            badInput(validationMessage("400.directory.confirmMode"))
        val approval = request.forceConfirm ?: request.expectedPreview
        if (request.dryRun && approval != null) badInput(validationMessage("400.directory.confirm"))
        val key = execute(id,if (request.dryRun) "dry_run" else "manual",actor,approval,request.forceConfirm != null)
        return historyQuery.detail(actor,id,key)
    }

    fun scheduled(id: String) = execute(id,"scheduled",null,null)

    fun due(): List<String> = sources.due()

    private fun execute(id: String, mode: String, actor: OperatorIdentity?, approval: DirectoryConfirmation?,
                        confirmMissing: Boolean = false): UUID {
        val run = runs.claim(id, mode, actor)
        try {
            val source = run.source
            val snapshot = if (source.kind == "ldap") directory.read(source) { runs.renew(run) }
            else {
                runs.checkAuthority(source)
                val vendor = vendors[source.kind] ?: directoryFailure("Unsupported cloud directory source.")
                val call = http.open(source) { runs.renew(run) }
                vendor.read(call)
            }
            val dryRun = mode == "dry_run"
            val plan = if (dryRun) runs.preview(run, actor) { changes.plan(source,snapshot) } else null
            runs.publish(run, actor, dryRun, snapshot.scopeGrants, approval, confirmMissing) { confirm ->
                plan ?: changes.apply(source, snapshot, confirmMissing, approval != null, confirm)
            }
        } catch (failure: Exception) {
            runs.cleanup(run, failure)
            throw failure
        }
        return run.key.id
    }
}
