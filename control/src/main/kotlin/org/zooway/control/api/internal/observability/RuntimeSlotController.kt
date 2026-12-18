package org.zooway.control.api.internal.observability

import org.zooway.common.slots.SlotBoot
import org.zooway.common.slots.SlotGrant
import org.zooway.common.slots.SlotManifest
import org.zooway.control.config.ReportReceiverSettings
import org.zooway.control.slots.runtime.RuntimeSlotService
import jakarta.servlet.http.HttpServletRequest
import java.security.MessageDigest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/internal/observability/slots")
internal class RuntimeSlotController(private val slots: RuntimeSlotService, config: ReportReceiverSettings) {
    private val token = ("Bearer " + config.token).toByteArray()
    private fun authorize(request: HttpServletRequest) {
        val auth = request.getHeaders("Authorization").asSequence().singleOrNull()
        if (auth == null || !MessageDigest.isEqual(auth.toByteArray(),token)) throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
    }
    @PostMapping("/acquire") fun acquire(request: HttpServletRequest,@RequestBody b: SlotBoot): SlotGrant {
        authorize(request)
        return slots.acquire(b) ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"No clean slot")
    }
    @PostMapping("/claim") fun claim(request: HttpServletRequest,@RequestBody b: SlotBoot): SlotGrant? {
        authorize(request)
        return slots.claim(b)
    }
    @PostMapping("/bound") fun bound(request: HttpServletRequest,@RequestBody g: SlotGrant) {
        authorize(request)
        slots.bound(g)
    }
    @PostMapping("/renew") fun renew(request: HttpServletRequest,@RequestBody g: SlotGrant): SlotGrant {
        authorize(request)
        return slots.renew(g)
    }
    @PostMapping("/prepare") fun prepare(request: HttpServletRequest,@RequestBody m: SlotManifest) {
        authorize(request)
        slots.prepare(m)
    }
    @PostMapping("/finish") fun finish(request: HttpServletRequest,@RequestBody m: SlotManifest) {
        authorize(request)
        slots.finish(m)
    }
}
