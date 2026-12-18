package org.zooway.control.api.admin.settings

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.turnstile.TurnstileInput
import org.zooway.control.turnstile.TurnstileService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
internal class TurnstileSettingsController(private val credentials: AccountCredentialsService, private val service: TurnstileService) {
    @GetMapping("/admin/settings/turnstile")
    fun settings(request: HttpServletRequest): Map<String, Any> {
        credentials.admin(request)
        return service.settings()
    }

    @PutMapping("/admin/settings/turnstile")
    fun save(request: HttpServletRequest, @RequestBody input: TurnstileInput): Map<String, Any> {
        credentials.admin(request)
        return service.save(input)
    }
}
