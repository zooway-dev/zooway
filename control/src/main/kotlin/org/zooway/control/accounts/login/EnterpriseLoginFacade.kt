package org.zooway.control.accounts.login

import org.zooway.common.access.WebAudience
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.LOGIN_METHOD_UNAVAILABLE
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.idp.ProviderLoginService
import org.zooway.control.http.badInput
import org.zooway.control.http.unauthorized
import jakarta.servlet.http.HttpServletRequest
import java.time.Duration
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseCookie
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service

internal class AuthorizationStartInput(val providerId: String, val redirectUri: String, val inviteCode: String? = null)
internal class AuthorizationCallbackInput(val providerId: String, val state: String, val code: String)
internal class DirectoryLoginInput(val providerId: String, val username: String, val password: String)

@Service
internal class EnterpriseLoginFacade(
    private val providers: ProviderLoginService,
    private val codes: ExternalAuthenticationService,
    private val oidc: OidcLoginService,
    private val vendor: VendorOAuthService,
    private val sessions: ExternalSessionService,
    private val attempts: PublicLoginAttempts
) {
    fun discover(audience: WebAudience) = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .body(providers.discover(audience.name.lowercase()))

    fun start(audience: WebAudience, kind: String, request: HttpServletRequest, input: AuthorizationStartInput): ResponseEntity<Map<String,String>> {
        attempts.startAuthorization(request,audience)
        val role = audience.name.lowercase()
        val provider = providers.active(input.providerId,role,kind)
        val cookieName = "__Host-llmgw-oidc-$role"
        val start = start(provider,role,input.redirectUri,binding(request,cookieName),input.inviteCode)
        val cookie = ResponseCookie.from(cookieName,start.binding).secure(true).httpOnly(true)
            .sameSite("Lax").path("/").maxAge(Duration.ofMinutes(5)).build()
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.SET_COOKIE,cookie.toString())
            .body(mapOf("authorizationUrl" to start.authorizationUrl))
    }

    fun start(provider: LoginProvider, audience: String, redirectUri: String, existingBinding: String?,
              inviteCode: String? = null): AuthorizationStart =
        codes.start(provider, audience, redirectUri, existingBinding, inviteCode) { state, nonce, challenge ->
            when (provider.kind) {
                "oidc" -> oidc.authorization(provider, redirectUri, state, nonce, challenge)
                "oauth2" -> vendor.authorization(provider, redirectUri, state, challenge)
                else -> unauthorized(LOGIN_METHOD_UNAVAILABLE)
            }
        }

    fun callback(audience: WebAudience, kind: String, request: HttpServletRequest, input: AuthorizationCallbackInput) =
        attempts.authenticate(request,audience,external=true) {
            val role = audience.name.lowercase()
            val provider = providers.active(input.providerId,role,kind)
            val principal = callback(provider,role,input.state,input.code,binding(request,"__Host-llmgw-oidc-$role"))
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(sessions.issue(provider,role,principal,request))
        }

    fun callback(provider: LoginProvider, audience: String, state: String, code: String, binding: String?): ExternalPrincipal =
        codes.callback(provider, audience, state, code, binding) { challenge ->
            when (provider.kind) {
                "oidc" -> oidc.exchange(provider, challenge.redirect, challenge.verifier, code, challenge.nonce)
                "oauth2" -> vendor.exchange(provider, challenge.redirect, challenge.verifier, code)
                    .copy(inviteCode = challenge.inviteCode.ifEmpty { null })
                else -> unauthorized(LOGIN_METHOD_UNAVAILABLE)
            }
        }

    fun directory(audience: WebAudience, request: HttpServletRequest, input: DirectoryLoginInput) =
        attempts.authenticate(request,audience,external=true) {
            val role = audience.name.lowercase()
            val provider = providers.active(input.providerId,role,"ldap")
            val principal = codes.authenticate(provider,input.username,input.password)
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(sessions.issue(provider,role,principal,request))
        }

    fun test(actor: OperatorIdentity, id: String) {
        // Authorization/configuration are read before connecting. No DB transaction is held across IdP I/O.
        val provider = providers.forSecurity(actor,id)
        if (provider.config.size() == 0) badInput("Configure the provider before testing it.")
        test(provider)
    }

    fun test(provider: LoginProvider) {
        when (provider.kind) {
            "oidc" -> oidc.test(provider)
            "oauth2" -> vendor.test(provider)
            "ldap" -> codes.testDirectory(provider)
            else -> badInput("Select a supported enterprise login provider.")
        }
    }

    private fun binding(request: HttpServletRequest, name: String) = request.cookies.orEmpty().filter { it.name == name }.singleOrNull()?.value
}
