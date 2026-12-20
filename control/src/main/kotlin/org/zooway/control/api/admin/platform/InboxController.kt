package org.zooway.control.api.admin.platform

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.publishing.InboxMessage
import org.zooway.control.publishing.PublishingPage
import org.zooway.control.publishing.TenantInboxService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
internal class InboxController(
    private val credentials: AccountCredentialsService,
    private val inbox: TenantInboxService,
) {
    @GetMapping("/admin/inbox/targets")
    fun targets(request: HttpServletRequest, @RequestParam(defaultValue = "1") page: Int,
                @RequestParam(defaultValue = "50") size: Int,
                @RequestParam(defaultValue = "") kind: String = "",
                @RequestParam(defaultValue = "") q: String = ""): PublishingPage {
        credentials.admin(request)
        return inbox.destinations(page, size, kind, q)
    }

    @GetMapping("/admin/inbox")
    fun campaigns(request: HttpServletRequest, @RequestParam(defaultValue = "1") page: Int,
                  @RequestParam(defaultValue = "50") size: Int): PublishingPage {
        credentials.admin(request)
        return inbox.campaigns(page, size)
    }

    @PostMapping("/admin/inbox/send")
    fun send(request: HttpServletRequest, @RequestBody input: InboxMessage): Map<String, Any?> {
        credentials.admin(request)
        return inbox.send(input)
    }
}
