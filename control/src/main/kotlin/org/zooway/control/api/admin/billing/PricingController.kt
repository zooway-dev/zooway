package org.zooway.control.api.admin.billing

import org.zooway.control.http.response.FinancialResponse
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.http.badInput
import org.zooway.control.http.response.JdbcColumns
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.DiagnosticVersion
import org.zooway.control.pricing.EndpointVersion
import org.zooway.control.pricing.GroupVersion
import org.zooway.control.pricing.PolicyVersion
import org.zooway.control.pricing.admin.PricingAdminService
import org.zooway.control.pricing.admin.PricePublicationGuard
import org.zooway.control.pricing.TeamVersion
import org.zooway.control.pricing.VersionStamp
import jakarta.servlet.http.HttpServletRequest
import org.zooway.control.pricing.lookup.EndpointCostsQuery
import org.zooway.control.accounts.operator
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/pricing")
internal class PricingController(private val credentials: AccountCredentialsService, private val admin: PricingAdminService,
                                 private val costs: EndpointCostsQuery) {
    @GetMapping("/endpoint-costs")
    fun endpointCosts(request: HttpServletRequest, @RequestParam id: String?, @RequestParam at: Instant?): List<Map<String,Any?>> {
        val actor = request.operator()
        return costs.costs(id, at ?: Instant.now(), includeReference = id != null && at == null && "pricing" in actor.permissions)
    }

    private fun mediaBinding(request: HttpServletRequest, binding: String): Pair<String, String> {
        credentials.admin(request)
        val path = binding.removePrefix("/")
        val slash = path.lastIndexOf('/')
        if (slash < 1 || slash == path.lastIndex) badInput("Expected an endpoint ID followed by a media API")
        return path.substring(0, slash) to path.substring(slash + 1)
    }

    @PutMapping("/prepaid-media/{*binding}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun setMediaLimits(request: HttpServletRequest, @PathVariable binding: String, @RequestBody limits: MediaPrepaidLimits) {
        val (endpoint, api) = mediaBinding(request, binding)
        admin.setMediaLimits(endpoint, api, limits)
    }

    @GetMapping("/prepaid-media/{*binding}")
    fun mediaLimits(request: HttpServletRequest, @PathVariable binding: String): MediaPrepaidLimits {
        val (endpoint, api) = mediaBinding(request, binding)
        return admin.mediaLimits(endpoint, api)
    }

    @GetMapping("/prepaid-media")
    fun mediaLimitList(request: HttpServletRequest): List<Map<String, Any?>> {
        credentials.admin(request)
        return admin.mediaLimits()
    }

    @DeleteMapping("/prepaid-media/{*binding}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun retireMediaLimits(request: HttpServletRequest, @PathVariable binding: String) {
        val (endpoint, api) = mediaBinding(request, binding)
        admin.retireMediaLimits(endpoint, api)
    }

    @PostMapping("/groups")
    @ResponseStatus(HttpStatus.CREATED)
    fun group(request: HttpServletRequest, @RequestParam id: String, @RequestBody version: GroupVersion): VersionStamp {
        credentials.admin(request)
        return admin.group(id, version)
    }

    @PostMapping("/teams")
    @ResponseStatus(HttpStatus.CREATED)
    fun team(request: HttpServletRequest, @RequestParam id: UUID, @RequestBody version: TeamVersion): VersionStamp {
        credentials.admin(request)
        return admin.team(id, version)
    }

    @PostMapping("/cards")
    @ResponseStatus(HttpStatus.CREATED)
    fun card(request: HttpServletRequest, @RequestParam id: String, @RequestBody version: CardVersion,
             @ModelAttribute guard: PricePublicationGuard): VersionStamp {
        credentials.admin(request)
        return admin.card(id, version, guard = guard)
    }

    @PostMapping("/endpoints")
    @ResponseStatus(HttpStatus.CREATED)
    fun endpoint(request: HttpServletRequest, @RequestParam id: String, @RequestParam purpose: String,
                 @RequestBody version: EndpointVersion, @ModelAttribute guard: PricePublicationGuard): VersionStamp {
        credentials.admin(request)
        return admin.endpoint(id, purpose, version, guard = guard)
    }

    @PostMapping("/diagnostics")
    @ResponseStatus(HttpStatus.CREATED)
    fun diagnostic(request: HttpServletRequest, @RequestParam id: String, @RequestBody version: DiagnosticVersion,
                   @ModelAttribute guard: PricePublicationGuard): VersionStamp {
        credentials.admin(request)
        return admin.diagnostic(id, version, guard)
    }

    @PostMapping("/models")
    @ResponseStatus(HttpStatus.CREATED)
    fun policy(request: HttpServletRequest, @RequestParam id: String, @RequestBody version: PolicyVersion,
               @ModelAttribute guard: PricePublicationGuard): VersionStamp {
        credentials.admin(request)
        return admin.policy(id, version, guard)
    }

    @FinancialResponse
    @GetMapping("/{resource}")
    @JdbcColumns
    fun history(request: HttpServletRequest, @PathVariable resource: String, @RequestParam(required = false) id: String?): List<Map<String, Any?>> {
        credentials.admin(request)
        return admin.history(resource, id)
    }

    @FinancialResponse
    @GetMapping("/{resource}", params=["page"])
    fun page(request: HttpServletRequest, @PathVariable resource: String, @RequestParam id: String?, @RequestParam page: Int,
             @RequestParam(defaultValue="50") size: Int): Map<String,Any> {
        credentials.admin(request)
        return admin.page(resource, id, page, size)
    }
}
