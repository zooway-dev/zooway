package org.zooway.control.api.admin.settings

import org.zooway.control.accounts.operator
import org.zooway.control.audit.AuditAttempt
import org.zooway.control.http.forbidden
import org.zooway.control.registration.TestMailService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@RestController
internal class TestMailController(private val service: TestMailService) {
    class Recipient(val email: String)

    @GetMapping("/admin/settings/test-email")
    fun status() = service.status()

    @PostMapping("/admin/settings/test-email")
    fun send(request: HttpServletRequest, @RequestBody input: Recipient): Map<String, Any> {
        val attempt = request.getAttribute(AuditAttempt::class.java.name) as? AuditAttempt ?: forbidden()
        return service.send(request.operator().userId, attempt, input.email)
    }
}
