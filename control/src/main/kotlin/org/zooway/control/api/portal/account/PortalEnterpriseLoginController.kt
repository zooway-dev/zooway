package org.zooway.control.api.portal.account

import org.zooway.common.access.WebAudience.PORTAL
import org.zooway.control.accounts.login.DirectoryLoginInput
import org.zooway.control.accounts.login.EnterpriseLoginFacade
import org.zooway.control.accounts.login.AuthorizationCallbackInput
import org.zooway.control.accounts.login.AuthorizationStartInput
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/account/identity")
internal class PortalEnterpriseLoginController(private val login: EnterpriseLoginFacade) {
    @GetMapping("/providers")
    fun providers() = login.discover(PORTAL)

    @PostMapping("/oidc/start", consumes=["application/json"])
    fun start(request: HttpServletRequest, @RequestBody input: AuthorizationStartInput) = login.start(PORTAL,"oidc",request,input)

    @PostMapping("/oidc/callback", consumes=["application/json"])
    fun callback(request: HttpServletRequest, @RequestBody input: AuthorizationCallbackInput) = login.callback(PORTAL,"oidc",request,input)

    @PostMapping("/oauth2/start", consumes=["application/json"])
    fun oauth2Start(request: HttpServletRequest, @RequestBody input: AuthorizationStartInput) = login.start(PORTAL,"oauth2",request,input)

    @PostMapping("/oauth2/callback", consumes=["application/json"])
    fun oauth2Callback(request: HttpServletRequest, @RequestBody input: AuthorizationCallbackInput) = login.callback(PORTAL,"oauth2",request,input)

    @PostMapping("/ldap/login", consumes=["application/json"])
    fun directory(request: HttpServletRequest, @RequestBody input: DirectoryLoginInput) = login.directory(PORTAL,request,input)
}
