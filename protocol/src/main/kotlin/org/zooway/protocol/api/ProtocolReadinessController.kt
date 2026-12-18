package org.zooway.protocol.api

import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.lifecycle.Readiness
import org.zooway.protocol.registry.EndpointRegistry
import org.springframework.boot.availability.ApplicationAvailability
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
internal class ProtocolReadinessController(
    private val catalog: EndpointRegistry, private val calls: InFlightCalls,
    private val availability: ApplicationAvailability, private val slot: org.zooway.common.slots.SlotAdmission? = null,
) {
    @GetMapping(Readiness.PATH)
    fun ready() = Readiness.response(availability, "model_catalog".takeUnless { catalog.loaded },
        catalog.managedCredentialIssue,
        "billing_mq".takeIf { org.zooway.common.billing.mq.BillingMqNode.active?.ready() == false },
        "slot".takeIf { slot != null && !slot.ready() }, "admission".takeUnless { calls.isAccepting })
}
