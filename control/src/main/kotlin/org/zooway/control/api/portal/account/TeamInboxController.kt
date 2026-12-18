package org.zooway.control.api.portal.account

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.publishing.TenantInboxService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
internal class TeamInboxController(
    private val credentials: AccountCredentialsService,
    private val inbox: TenantInboxService,
) {
    @GetMapping("/account/inbox")
    fun messages(request: HttpServletRequest, @RequestParam(defaultValue = "1") page: Int,
                 @RequestParam(defaultValue = "50") size: Int) = inbox.messages(credentials.user(request), page, size)

    @GetMapping("/account/inbox/unread-count")
    fun unread(request: HttpServletRequest) = mapOf("unread" to inbox.unread(credentials.user(request)))

    @PostMapping("/account/inbox/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun read(request: HttpServletRequest, @PathVariable id: UUID) = inbox.markRead(credentials.user(request), id)

    @PostMapping("/account/inbox/read-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun readAll(request: HttpServletRequest) = inbox.markRead(credentials.user(request), null)
}
