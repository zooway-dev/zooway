package org.zooway.control.catalog

import org.springframework.http.HttpStatus
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

internal class CatalogRevisionManager(private val tx: TransactionTemplate, private val repo: ModelCatalogRepo) {
    fun change(action: () -> Unit) { tryChange { action(); true } }

    // Hold the singleton revision row until both the edit and its published version commit.
    fun tryChange(expectedRevision: Long? = null, action: () -> Boolean): Boolean = tx.execute {
        val current = repo.lockRevision()
        if (expectedRevision != null && current != expectedRevision) throw ResponseStatusException(
            HttpStatus.CONFLICT, "Catalog changed during endpoint validation")
        action().also { if (it) repo.advanceRevision() }
    }

    /** Each row can report its own error. The revision, prices, credentials and audit still commit as one edit. */
    fun importChannels(dryRun: Boolean, rows: List<ImportResult>, audit: () -> Unit,
                       applyRow: (ImportResult) -> ImportResult): ImportReport = tx.execute { status ->
        val results = rows.toMutableList()
        change {
            for (row in rows.sortedBy { it.kind != "provider" }) {
                val savepoint = status.createSavepoint()
                val result = applyRow(row)
                if (!result.valid) status.rollbackToSavepoint(savepoint)
                status.releaseSavepoint(savepoint)
                results[row.index] = result
            }
        }
        val applied = !dryRun && results.all { it.valid }
        if (applied) audit() else status.setRollbackOnly()
        ImportReport(dryRun, applied, results)
    }
}

internal data class ImportResult(val index: Int, val kind: String?, val id: String?, val valid: Boolean, val error: String? = null)

internal data class ImportReport(val dryRun: Boolean, val applied: Boolean, val items: List<ImportResult>)
