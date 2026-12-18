package org.zooway.control.accounts.login

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyOperation
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.http.unauthorized
import java.security.MessageDigest
import java.text.ParseException
import java.time.Instant
import tools.jackson.databind.JsonNode

internal object OidcTokens {
    fun supports(jwks: JsonNode): Boolean = signingKeys(jwks).isNotEmpty()

    fun verify(token: String, jwks: JsonNode, issuer: String, client: String, nonce: String): ExternalPrincipal {
        if (token.isEmpty() || token.length > 32768) unauthorized()
        try {
            val jwt = SignedJWT.parse(token)
            val header = jwt.header
            if (header.algorithm != JWSAlgorithm.RS256 || !header.criticalParams.isNullOrEmpty()) unauthorized()
            val key = signingKeys(jwks).singleOrNull { header.keyID == null || it.keyID == header.keyID } ?: unauthorized()
            if (!jwt.verify(RSASSAVerifier(key.toRSAPublicKey()))) unauthorized()
            return principal(jwt.jwtClaimsSet, issuer, client, nonce)
        } catch (_: ParseException) {
            unauthorized()
        } catch (_: JOSEException) {
            unauthorized()
        }
    }

    private fun signingKeys(jwks: JsonNode): List<RSAKey> {
        val keys = try {
            JWKSet.parse(jwks.toString()).keys
        } catch (_: ParseException) {
            return emptyList()
        }
        return keys.filterIsInstance<RSAKey>().filter { key ->
            !key.isPrivate && key.size() >= 2048 && (key.keyUse == null || key.keyUse == KeyUse.SIGNATURE) &&
                (key.keyOperations == null || KeyOperation.VERIFY in key.keyOperations) &&
                (key.algorithm == null || key.algorithm == JWSAlgorithm.RS256)
        }
    }

    private fun principal(claims: JWTClaimsSet, issuer: String, client: String, nonce: String): ExternalPrincipal {
        val audience = claims.audience.orEmpty()
        val party = claims.getStringClaim("azp")
        // Each registration trusts one client. An azp claim does not authorize additional audiences.
        if (claims.issuer != issuer || audience != listOf(client) || party != null && party != client) unauthorized()
        val now = Instant.now()
        val expires = claims.expirationTime?.toInstant() ?: unauthorized()
        val issued = claims.issueTime?.toInstant() ?: unauthorized()
        if (expires <= now || issued >= expires || issued > now.plusSeconds(60) ||
            claims.notBeforeTime?.toInstant()?.isAfter(now.plusSeconds(60)) == true) unauthorized()
        val received = claims.getStringClaim("nonce") ?: unauthorized()
        if (!MessageDigest.isEqual(nonce.toByteArray(Charsets.UTF_8), received.toByteArray(Charsets.UTF_8))) unauthorized()
        val subject = claims.subject?.takeIf { it.isNotBlank() && it.length <= 255 && it.all { c -> c.code in 32..126 } } ?: unauthorized()
        val username = (claims.getClaim("preferred_username") as? String)
            ?.takeIf { it.length <= 254 && it.none(Char::isISOControl) }.orEmpty()
        val email = if (claims.getClaim("email_verified") == true) claims.getClaim("email") as? String else null
        return ExternalPrincipal.fromProviderProfile(subject, username, email, claims.getClaim("name") as? String)
    }
}
