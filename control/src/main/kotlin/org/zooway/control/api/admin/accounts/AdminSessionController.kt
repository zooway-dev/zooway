package org.zooway.control.api.admin.accounts

import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.site.SiteService

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.operator.NavigationService
import org.zooway.control.accounts.PasswordLogin
import org.zooway.control.accounts.login.PublicLoginAttempts
import org.zooway.common.access.WebAudience
import org.zooway.control.accounts.operator
import org.zooway.control.http.controlRequestId
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
internal class AdminSessionController(private val accounts: AccountCredentialsService,
                                      private val site: SiteService,
                                      private val navigation: NavigationService,
                                      private val mq: org.zooway.common.billing.mq.BillingMqStatusSource? = null,
                                      private val attempts: PublicLoginAttempts = PublicLoginAttempts()) {
    class ChangePassword(val login: String, val currentPassword: String, val newPassword: String)
    class PortalPassword(val currentPassword: String, val newPassword: String)

    @PostMapping("/admin/auth/login")
    fun login(request: HttpServletRequest, @RequestBody input: PasswordLogin): ResponseEntity<Map<String, Any>> {
        val token = attempts.authenticate(request, WebAudience.ADMIN) { accounts.loginOperator(input.login, input.password) }
        val result = if (token == null) mapOf("passwordChangeRequired" to true) else {
            val actor = accounts.operatorSession(token, loginResponse = true)
            actor.sessionDetails() + navigation.session(actor.userId, credentialDigest(token)) +
                mapOf("sessionToken" to token, "passwordChangeRequired" to false)
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result)
    }

    @PostMapping("/admin/auth/change-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun changePassword(request: HttpServletRequest, @RequestBody input: ChangePassword) =
        attempts.authenticate(request, WebAudience.ADMIN) {
            accounts.changeOperatorPassword(input.login, input.currentPassword, input.newPassword,
                request.controlRequestId(), request.requestURI)
        }

    @PutMapping("/admin/me/portal-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun setPortalPassword(request: HttpServletRequest, @RequestBody input: PortalPassword) =
        attempts.authenticate(request, WebAudience.ADMIN) {
            accounts.setPortalPassword(request.operator(), accounts.operatorDigest(request), input.currentPassword, input.newPassword)
        }

    @GetMapping("/admin/auth/session")
    fun session(request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        val actor = request.operator()
        val digest = accounts.operatorDigest(request)
        val current = actor.sessionDetails() + navigation.session(actor.userId, digest) +
            accounts.portalPasswordStatus(actor.userId, digest) +
            mapOf("timeZone" to DeploymentTime.zone.id,
            "mqStatus" to mq?.status(), "sitePreset" to site.sitePreset())
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(current)
    }

    @DeleteMapping("/admin/auth/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun logout(request: HttpServletRequest) = accounts.logoutOperator(request)

}
