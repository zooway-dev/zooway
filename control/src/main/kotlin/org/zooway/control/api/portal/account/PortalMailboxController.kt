package org.zooway.control.api.portal.account

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.Contacts
import org.zooway.control.registration.MailboxCodesService
import org.zooway.control.turnstile.TurnstileService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/account")
internal class PortalMailboxController(private val codes: MailboxCodesService, private val credentials: AccountCredentialsService,
                                       private val turnstile: TurnstileService) {
    class MailRequest(val email: String, val turnstileToken: String? = null)
    class PasswordReset(val email: String, val code: String, val newPassword: String)

    @PostMapping("/password-reset/email")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun resetEmail(@RequestBody body: MailRequest) {
        turnstile.verify("password_reset", body.turnstileToken)
        codes.requestReset(body.email)
    }

    @PostMapping("/password-reset/confirm")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun reset(@RequestBody body: PasswordReset) = codes.reset(body.email, body.code, body.newPassword)

    @PostMapping("/me/contacts/email-verification")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun verifyContact(request: HttpServletRequest, @RequestBody body: MailRequest) =
        codes.requestContact(credentials.user(request), body.email)

    @PutMapping("/me/contacts")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun contacts(request: HttpServletRequest, @RequestBody body: Contacts) =
        codes.contacts(credentials.user(request), body)
}
