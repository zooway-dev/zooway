package org.zooway.control.accounts.management

import java.util.UUID

internal data class ImportedRow(val index: Int, val type: String, val id: UUID, val changed: Boolean)

internal data class AccountImportResult(val dryRun: Boolean, val rowCount: Int, val items: List<ImportedRow>)
