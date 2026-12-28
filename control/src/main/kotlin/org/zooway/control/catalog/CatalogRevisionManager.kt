package org.zooway.control.catalog

import org.zooway.control.http.conflict
import org.zooway.control.http.validationMessage
import org.springframework.transaction.support.TransactionTemplate

internal class CatalogRevisionManager(private val tx: TransactionTemplate, private val repo: ModelCatalogRepo) {
    fun change(expectedRevision: Long? = null, action: () -> Unit) { tryChange(expectedRevision) { action(); true } }

    // Hold the singleton revision row until both the edit and its published version commit.
    fun tryChange(expectedRevision: Long? = null, action: () -> Boolean): Boolean = tx.execute {
        val current = repo.lockRevision()
        if (expectedRevision != null && current != expectedRevision) conflict(validationMessage("409.catalog.changed"))
        action().also { if (it) repo.advanceRevision() }
    }

    // Alias and transport edits can otherwise both pass checks against the previous committed values.
    // Serialize these two short Control writes on the same revision row. An alias edit only refreshes access.
    fun updateKeyHeaders(write: () -> Unit) = tx.executeWithoutResult {
        repo.lockRevision()
        write()
        repo.checkKeyHeaderBindings()
    }

    /** Each row can report its own error. The revision, prices, credentials and audit still commit as one edit. */
    fun importChannels(dryRun: Boolean, rows: List<ImportResult>, expectedRevision: Long?, audit: () -> Unit,
                       applyRow: (ImportResult) -> ImportResult): ImportReport = tx.execute { status ->
        val results = rows.toMutableList()
        change(expectedRevision) {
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
