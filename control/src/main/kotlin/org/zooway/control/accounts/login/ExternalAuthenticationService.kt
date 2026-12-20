package org.zooway.control.accounts.login

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.LOGIN_METHOD_UNAVAILABLE
import org.zooway.control.accounts.idp.LdapLoginClient
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.state.AuthorizationChallenge
import org.zooway.control.accounts.state.ExternalAuthStateRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.unauthorized
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

private val INVALID_AUTHORIZATION: String get() = uiText("auth.verification")

internal class AuthorizationStart(val authorizationUrl: String, val binding: String)

@Service
internal class ExternalAuthenticationService(
    private val states: ExternalAuthStateRepo,
    private val ldap: LdapLoginClient
) {
    private val random = SecureRandom()
    private val base64 = Base64.getUrlEncoder().withoutPadding()

    fun start(provider: LoginProvider, audience: String, redirectUri: String, existingBinding: String?,
              inviteCode: String?, authorize: (state: String, nonce: String, challenge: String) -> String): AuthorizationStart {
        if (inviteCode != null && (!provider.social || audience != "portal" || inviteCode.length !in 1..64 ||
                inviteCode.any { it.isWhitespace() || it.isISOControl() })) badInput(uiText("auth.invite"))
        if (!provider.allows(audience)) unauthorized(LOGIN_METHOD_UNAVAILABLE)
        val redirects = provider.config.path(if (audience == "portal") "portalRedirectUris" else "adminRedirectUris")
        if (!redirects.isArray || redirects.none { it.isString && it.stringValue() == redirectUri })
            badInput("Select a registered callback for this login page.")
        // The hosted login pages all accept letters and digits, including WeCom's state parameter.
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        val state = buildString { repeat(43) { append(alphabet[random.nextInt(alphabet.length)]) } }
        val binding = existingBinding?.takeIf(::validToken) ?: token()
        val nonce = token()
        val verifier = token()
        val challenge = base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        val url = authorize(state, nonce, challenge)
        states.issue(credentialDigest(state), provider.id, provider.version, audience, credentialDigest(binding),
            AuthorizationChallenge(nonce, verifier, redirectUri, inviteCode.orEmpty()))
        return AuthorizationStart(url, binding)
    }

    fun callback(provider: LoginProvider, audience: String, state: String, code: String, binding: String?,
                 exchange: (AuthorizationChallenge) -> ExternalPrincipal): ExternalPrincipal {
        if (!provider.allows(audience) || !validToken(state) || binding == null || !validToken(binding) ||
            code.isBlank() || code.length > 8192 || code.any(Char::isISOControl)) unauthorized(INVALID_AUTHORIZATION)
        val challenge = states.consume(credentialDigest(state), provider.id, provider.version, audience, credentialDigest(binding))
            ?: unauthorized(INVALID_AUTHORIZATION)
        return try {
            exchange(challenge)
        } catch (failure: ResponseStatusException) {
            if (failure.statusCode == HttpStatus.UNAUTHORIZED && failure.reason.isNullOrBlank()) unauthorized(INVALID_AUTHORIZATION)
            throw failure
        }
    }

    fun authenticate(provider: LoginProvider, username: String, password: String): ExternalPrincipal =
        ldap.authenticate(provider, username, password)

    fun testDirectory(provider: LoginProvider) = ldap.test(provider)

    private fun validToken(value: String) = value.length == 43 &&
        value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

    private fun token(): String = base64.encodeToString(ByteArray(32).also(random::nextBytes))
}
