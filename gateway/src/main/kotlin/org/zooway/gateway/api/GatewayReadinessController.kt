package org.zooway.gateway.api

import org.zooway.common.catalog.EndpointValidationResults
import org.zooway.common.lifecycle.Readiness
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.providerconcurrency.ProviderConcurrencyAdmission
import org.zooway.gateway.routing.GatewayModels
import org.springframework.boot.availability.ApplicationAvailability
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
internal class GatewayReadinessController(
    private val access: ManagedAccess, private val models: GatewayModels, private val calls: InFlightCalls,
    private val provider: ProviderConcurrencyAdmission,
    private val availability: ApplicationAvailability, private val slot: org.zooway.common.slots.SlotAdmission? = null,
    private val embeddedProtocol: EndpointValidationResults? = null,
) {
    @GetMapping(Readiness.PATH)
    fun ready() = Readiness.response(availability, "account_snapshot".takeUnless { access.snapshotReady },
        "provider_concurrency".takeUnless { provider.snapshotReady },
        embeddedProtocol?.managedCredentialIssue,
        "billing_mq".takeIf { org.zooway.common.billing.mq.BillingMqNode.active?.ready() == false },
        "slot".takeIf { slot != null && !slot.ready() }, "model_catalog".takeUnless { models.loaded }, "admission".takeUnless { calls.isAccepting })
}
