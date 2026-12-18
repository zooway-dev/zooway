package org.zooway.common.lifecycle

import org.springframework.boot.availability.ApplicationAvailability
import org.springframework.boot.availability.ReadinessState
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity

data class Readiness(val status: String, val missing: List<String>) {
    companion object {
        const val PATH = "/readyz"

        fun response(availability: ApplicationAvailability, vararg dependencies: String?): ResponseEntity<Readiness> {
            val missing = dependencies.filterNotNull().toMutableList()
            if (availability.readinessState != ReadinessState.ACCEPTING_TRAFFIC) missing.add("application")
            val ready = missing.isEmpty()
            return ResponseEntity.status(if (ready) HttpStatus.OK else HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore()).body(Readiness(if (ready) "ready" else "unavailable", missing))
        }
    }
}
