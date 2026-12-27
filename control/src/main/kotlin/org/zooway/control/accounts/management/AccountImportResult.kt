package org.zooway.control.accounts.management

import com.fasterxml.jackson.annotation.JsonInclude
import java.util.UUID

internal data class ImportedRow(val index: Int, val type: String, val id: UUID, val changed: Boolean,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val internalUse: Boolean? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val billingMode: String? = null)

internal data class AccountImportResult(val dryRun: Boolean, val rowCount: Int, val items: List<ImportedRow>)
