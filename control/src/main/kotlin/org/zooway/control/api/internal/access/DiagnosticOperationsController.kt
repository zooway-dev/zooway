package org.zooway.control.api.internal.access

import org.zooway.common.delegation.DIAGNOSTIC_AUTHORIZATION_PATH
import org.zooway.common.delegation.DIAGNOSTIC_REPORT_PATH
import org.zooway.common.delegation.ProbeEstimate
import org.zooway.common.delegation.ProviderDiscoveryTarget
import org.zooway.control.diagnostics.EndpointProbeFacade
import org.zooway.control.http.badInput
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.accounts.operator.OperatorAccountService
import org.zooway.control.accounts.operator.OperatorAudit
import org.zooway.control.accounts.operator
import org.zooway.control.catalog.channel.EndpointDiagnosticService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import tools.jackson.databind.node.ObjectNode

@RestController
internal class DiagnosticOperationsController(
    private val credentials: CatalogTokens,
    private val accounts: OperatorAccountService,
    private val diagnostics: EndpointDiagnosticService,
    private val preview: EndpointProbeFacade,
) {
    @PostMapping(DIAGNOSTIC_AUTHORIZATION_PATH)
    fun authorize(request: HttpServletRequest, @PathVariable operation: String, @RequestParam target: String,
                  @RequestBody(required = false) sample: ProbeEstimate? = null): Any {
        if (operation == "probe-limits") return preview.limits(target, sample ?: badInput("Expected a media probe"))
        if (operation == "probe-estimate") return preview.estimate(target, sample ?: badInput("Expected a diagnostic plan"))
        if (operation == "discover-models") return ProviderDiscoveryTarget(target, diagnostics.authorizeDiscovery(target))
        val identity = accounts.authorizeDiagnostic(request.operator().userId, operation, target)
        request.setAttribute(OperatorAudit.targetDetails,"operation=$operation, target=$target, teamId=${identity.teamId}, keyId=${identity.keyId}")
        return identity
    }

    @PutMapping(DIAGNOSTIC_REPORT_PATH)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun save(request: HttpServletRequest, @RequestParam("endpointId") id: String, @RequestBody body: ObjectNode) {
        credentials.admin(request)
        diagnostics.save(id, body)
    }
}
