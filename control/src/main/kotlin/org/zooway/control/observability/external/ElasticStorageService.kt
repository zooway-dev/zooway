package org.zooway.control.observability.external

import org.zooway.common.i18n.uiText
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.InferenceRetention
import org.zooway.control.http.ControlProblem
import org.zooway.control.observability.elastic.ElasticStorageEsStore
import java.time.LocalDate
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
internal class ElasticStorageService(
    private val external: ExternalObservability,
    private val history: InferenceRetention,
    private val cleanup: ElasticCleanupManager,
) {
    private val storage = ElasticStorageEsStore(external.pull)

    fun inventory(): Map<String,Any> {
        val indices = external.archive?.indices ?: return mapOf("enabled" to false,"indices" to emptyList<Any>())
        return try {
            storage.inventory(indices)
        } catch (_: ResponseStatusException) {
            mapOf("enabled" to true, "inventoryStatus" to "unavailable", "code" to "STORAGE_ES_UNAVAILABLE",
                "detail" to uiText("storage.elastic"), "indices" to emptyList<Any>(),
                "disk" to mapOf("diskProbeStatus" to "unavailable", "availableDiskBytes" to -1L))
        }
    }

    fun clean(family: String, day: LocalDate?, before: LocalDate?): Map<String,Any> {
        val target = external.archive?.indices
            ?: throw ControlProblem(HttpStatus.CONFLICT, "STORAGE_ES_DISABLED", "backend", "Elasticsearch is not configured")
        if (family !in target.families || (day == null) == (before == null))
            throw ControlProblem(HttpStatus.BAD_REQUEST, "STORAGE_INVALID_SELECTION", "family", "Choose one data family and one of day or before")
        val today = LocalDate.now(DeploymentTime.zone)
        if (day != null && day >= today || before != null && before > today)
            throw ControlProblem(HttpStatus.CONFLICT, "STORAGE_DAY_ACTIVE", "day", "Today and future dates are protected")
        val cutoff = (before ?: requireNotNull(day).plusDays(1)).atStartOfDay(DeploymentTime.zone).toInstant()
        return cleanup.tryCleanup { storage.clean(target, family, day, before, cutoff) }
            ?: throw ControlProblem(HttpStatus.CONFLICT, "STORAGE_CLEANUP_BUSY", "family", "Another cleanup is active")
    }

    @Scheduled(fixedDelay = 3_600_000)
    fun expire() {
        val target = external.archive ?: return
        cleanup.tryCleanup { started -> storage.expire(target, started, history) }
    }
}
