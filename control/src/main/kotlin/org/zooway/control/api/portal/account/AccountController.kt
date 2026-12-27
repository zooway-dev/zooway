package org.zooway.control.api.portal.account

import org.zooway.control.http.response.FinancialResponse
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.portal.AccountProfileService
import org.zooway.control.accounts.PasswordLogin
import org.zooway.control.accounts.login.PublicLoginAttempts
import org.zooway.common.access.WebAudience
import org.zooway.control.accounts.keys.IssuedKey
import org.zooway.control.accounts.keys.KeyGuardrails
import org.zooway.control.accounts.keys.KeyRequest
import org.zooway.control.accounts.keys.KeyRetryPolicy
import org.zooway.control.accounts.keys.PortalKeyService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/account")
internal class AccountController(
    private val credentials: AccountCredentialsService,
    private val profile: AccountProfileService,
    private val keys: PortalKeyService,
    private val attempts: PublicLoginAttempts = PublicLoginAttempts(),
) {
    class SessionToken(val sessionToken: String)
    class PasswordChange(val currentPassword: String, val newPassword: String)
    data class InferenceVisibility(val visible: Boolean?)
    data class ProtocolConversion(val allowProtocolConversion: Boolean?)

    @PostMapping("/login")
    fun login(request: HttpServletRequest, @RequestBody input: PasswordLogin) =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(SessionToken(
            attempts.authenticate(request, WebAudience.PORTAL) { credentials.login(input.login, input.password) }))

    @DeleteMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun logout(request: HttpServletRequest) = credentials.logout(request)

    @FinancialResponse
    @GetMapping("/me")
    fun me(request: HttpServletRequest) = profile.me(credentials.portalDigest(request))

    @PutMapping("/me/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun password(request: HttpServletRequest, @RequestBody input: PasswordChange) =
        attempts.authenticate(request, WebAudience.PORTAL) {
            credentials.changePortalPassword(credentials.portalDigest(request), input.currentPassword, input.newPassword)
        }

    @PutMapping("/me/inference-visibility")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun visibility(request: HttpServletRequest, @RequestBody value: InferenceVisibility) =
        profile.visibility(credentials.user(request), value.visible)

    @FinancialResponse
    @GetMapping("/keys")
    fun keys(request: HttpServletRequest, @RequestParam(required = false) teamId: UUID? = null,
             @RequestParam(defaultValue = "own") scope: String = "own") =
        keys.list(credentials.user(request), teamId, scope)

    @PostMapping("/keys")
    fun create(request: HttpServletRequest, @RequestBody input: KeyRequest): ResponseEntity<IssuedKey> =
        ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(keys.issue(credentials.user(request), input))

    @PutMapping("/teams/{team}/protocol-conversion")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun teamConversion(request: HttpServletRequest, @PathVariable team: UUID, @RequestBody policy: ProtocolConversion) =
        profile.teamConversion(credentials.user(request), team, policy.allowProtocolConversion)

    @PutMapping("/keys/{key}/protocol-conversion")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun keyConversion(request: HttpServletRequest, @PathVariable key: UUID, @RequestBody policy: ProtocolConversion) =
        keys.conversion(credentials.user(request), key, policy.allowProtocolConversion)

    @PutMapping("/keys/{key}/guardrails")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun guardrails(request: HttpServletRequest, @PathVariable key: UUID, @RequestBody input: KeyGuardrails) =
        keys.guardrails(credentials.user(request), key, input)

    @PutMapping("/keys/{key}/policy")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun policy(request: HttpServletRequest, @PathVariable key: UUID, @RequestBody policy: KeyRetryPolicy) =
        keys.policy(credentials.user(request), key, policy)

    @DeleteMapping("/keys/{key}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun revoke(request: HttpServletRequest, @PathVariable key: UUID) = keys.revoke(credentials.user(request), key)
}
