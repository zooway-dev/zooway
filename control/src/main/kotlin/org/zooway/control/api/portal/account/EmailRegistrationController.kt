package org.zooway.control.api.portal.account

import org.zooway.control.registration.EmailRegistration
import org.zooway.control.turnstile.TurnstileService
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/account/registration")
internal class EmailRegistrationController(private val registrations: EmailRegistration, private val turnstile: TurnstileService) {
    class MailRequest(val email: String, val turnstileToken: String? = null)
    class Confirmation(val email: String, val code: String, val password: String, val inviteCode: String? = null)

    @PostMapping("/email")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun requestEmail(@RequestBody input: MailRequest) {
        turnstile.verify("signup", input.turnstileToken)
        registrations.sendVerification(input.email)
    }

    @PostMapping("/confirm")
    @ResponseStatus(HttpStatus.CREATED)
    fun confirm(@RequestBody input: Confirmation) =
        registrations.register(input.email, input.code, input.password, input.inviteCode)
}
