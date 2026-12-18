package org.zooway.control.api.portal.settings

import org.zooway.control.turnstile.TurnstileService
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
internal class PublicTurnstileController(private val service: TurnstileService) {
    @GetMapping("/settings/public")
    fun publicSettings() = service.publicSettings()
}
