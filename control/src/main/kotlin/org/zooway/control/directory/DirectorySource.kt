package org.zooway.control.directory

import com.fasterxml.jackson.annotation.JsonAnySetter
import org.zooway.control.audit.AuditAttempt
import org.zooway.control.http.badInput
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import tools.jackson.databind.JsonNode

internal data class DirectorySource(val id: String, val kind: String, val providerId: String, val authoritative: Boolean,
    val enabled: Boolean, val version: Long, val secretEnv: String, val config: JsonNode,
    val maxDisableRatio: BigDecimal, val maxDisableMinCount: Int, val providerVersion: Instant = Instant.EPOCH,
    val name: String = id, val intervalMinutes: Int = 60, val observedGrants: Set<String> = emptySet())

internal class DirectorySourceInput(val name: String? = null, val kind: String? = null, val identityProviderId: String? = null,
    val authoritativeForDisable: Boolean? = null, val enabled: Boolean? = null, val scheduleIntervalMinutes: Int? = null,
    val maxDisableRatio: BigDecimal? = null, val maxDisableMinCount: Int? = null, val secretEnv: String? = null,
    val config: JsonNode? = null) {
    @JsonAnySetter fun unknown(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") value: JsonNode?) {
        badInput("Unknown directory source setting.")
    }
}

internal data class DirectoryRunRequest(val dryRun: Boolean = true, val forceConfirm: DirectoryConfirmation? = null,
    val expectedPreview: DirectoryConfirmation? = null)
internal data class DirectoryConfirmation(val runId: UUID, val configVersion: Long, val diffDigest: String)

internal val NO_RUN = UUID(0,0)
internal data class DirectoryRunKey(val id: UUID, val created: Timestamp, val audit: AuditAttempt)
internal data class DirectoryLease(val source: DirectorySource, val key: DirectoryRunKey, val owner: String, val epoch: Long)
