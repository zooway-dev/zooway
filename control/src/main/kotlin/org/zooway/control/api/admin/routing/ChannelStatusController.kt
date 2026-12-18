package org.zooway.control.api.admin.routing

import org.zooway.common.routing.ChannelRouting.*
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.routing.ChannelHealthService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
internal class ChannelStatusController(private val auth: CatalogTokens, private val health: ChannelHealthService) {
    data class Rotation(val expectedEpoch: Long)

    @PostMapping("/admin/catalog/channel-health/{endpoint}/credential-rotated")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun rotated(request: HttpServletRequest, @PathVariable endpoint: String, @RequestBody change: Rotation) {
        auth.admin(request)
        health.credentialRotated(endpoint, change.expectedEpoch)
    }

    @GetMapping("/admin/catalog/channel-health")
    fun status(request: HttpServletRequest): Map<String, Map<String, State>> {
        auth.admin(request)
        val view = health.view()
        return view.targets().mapValues { (_, target) ->
            mapOf("endpoint" to target.endpointScope(), "credential" to target.credentialScope()).mapNotNull { (kind, key) ->
                view.states()[key]?.let { kind to it }
            }.toMap()
        }.filterValues { it.isNotEmpty() }
    }
}
