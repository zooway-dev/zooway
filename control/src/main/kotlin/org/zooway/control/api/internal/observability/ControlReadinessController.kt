package org.zooway.control.api.internal.observability

import org.zooway.common.lifecycle.Readiness
import org.zooway.control.catalog.runtime.RuntimeCatalogFacade
import org.springframework.boot.availability.ApplicationAvailability
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
internal class ControlReadinessController(
    private val availability: ApplicationAvailability,
    private val catalog: RuntimeCatalogFacade,
) {
    @GetMapping(Readiness.PATH)
    fun ready() = Readiness.response(availability, catalog.credentialProblem)
}
