package org.zooway.control.pricing.admin

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.DiagnosticVersion
import org.zooway.control.pricing.EndpointVersion
import org.zooway.control.pricing.GroupVersion
import org.zooway.control.pricing.PolicyVersion
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.TeamVersion
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class PricingAdminService(
    private val manager: PricingAdminManager,
    private val pricing: PricingQuery,
    private val query: PricingAdminQuery,
) {
    private val checkWindow: CheckPriceWindow = pricing::checkPriceWindow

    fun mediaLimits() = query.mediaLimits()
    fun mediaLimits(endpoint: String, api: String) = query.mediaLimits(endpoint, api)
    fun setMediaLimits(endpoint: String, api: String, limits: MediaPrepaidLimits) = manager.setMediaLimits(endpoint, api, limits)
    fun retireMediaLimits(endpoint: String, api: String) = manager.retireMediaLimits(endpoint, api)

    fun group(id: String, v: GroupVersion) = manager.group(id, v, checkWindow)
    fun team(teamId: UUID, v: TeamVersion) = manager.team(teamId, v, checkWindow)
    fun card(id: String, v: CardVersion, auditVersion: Boolean = true, guard: PricePublicationGuard = PricePublicationGuard()) =
        manager.card(id, v, checkWindow, auditVersion, guard)
    fun endpoint(id: String, purpose: String, v: EndpointVersion, auditVersion: Boolean = true,
                 guard: PricePublicationGuard = PricePublicationGuard()) =
        manager.endpoint(id, purpose, v, checkWindow, auditVersion, guard)
    fun policy(model: String, v: PolicyVersion, guard: PricePublicationGuard = PricePublicationGuard()) =
        manager.policy(model, v, checkWindow, guard)
    fun diagnostic(model: String, v: DiagnosticVersion, guard: PricePublicationGuard) =
        manager.diagnostic(model, v, guard, checkWindow) { at ->
            val card = pricing.diagnosticCard(model, v, at)
            card != null && query.diagnosticAccess(v.teamId, model, card.currency, at)
        }

    fun page(resource: String, key: String?, number: Int, size: Int) = query.page(resource, key, number, size)
    fun history(resource: String, key: String?) = query.history(resource, key)
}
