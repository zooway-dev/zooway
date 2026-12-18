package org.zooway.control.accounts

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.PlainJWT
import com.nimbusds.jwt.SignedJWT
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.login.OidcTokens
import java.time.Instant
import java.util.Date
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper

class OidcTokensTest {
    private val now = Instant.now()
    private val key = RSAKeyGenerator(2048).keyID("one").generate()
    private val publicKeys = JsonMapper.shared().readTree(JWKSet(key.toPublicJWK()).toString())
    private fun claims() = JWTClaimsSet.Builder().issuer("issuer").subject("stable-subject").audience("client")
        .issueTime(Date.from(now.minusSeconds(1))).expirationTime(Date.from(now.plusSeconds(120))).claim("nonce", "challenge")
        .claim("email", "unverified@example.test")
    private fun token(claims: JWTClaimsSet.Builder, signer: RSAKey = key): String =
        SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("one").build(), claims.build())
            .also { it.sign(RSASSASigner(signer)) }.serialize()
    private fun verify(value: String) = OidcTokens.verify(value, publicKeys, "issuer", "client", "challenge")

    @Test fun `subject is stable and email requires an actual boolean verified claim`() {
        val valid = claims().claim("azp", "client").claim("email_verified", "true")
        assertEquals(ExternalPrincipal("stable-subject", ""), verify(token(valid)))
        assertEquals("unverified@example.test", verify(token(valid.claim("email_verified", true))).email)
    }

    @Test fun `optional provider profile can be incomplete or malformed while a signed subject remains usable`() {
        val claims = claims().claim("email_verified", true).claim("preferred_username", "person")
        for ((email, name) in listOf("N/A" to "x".repeat(121), "a@@b" to listOf("not", "text"),
                "user name@example.test" to "",
                "valid@example.test\r" to "line\nbreak", "a".repeat(254) + "@b" to "",
                listOf("wrong-type") to " ")) {
            assertEquals(ExternalPrincipal("stable-subject", "person"), verify(token(claims.claim("email", email).claim("name", name))))
        }
        assertEquals(ExternalPrincipal("stable-subject", "person", "user@example.test", "Directory User"),
            verify(token(claims.claim("email", " USER@EXAMPLE.TEST ").claim("name", " Directory User "))))
        assertEquals(ExternalPrincipal("stable-subject", "person", displayName = "Directory User"),
            verify(token(claims.claim("email", "a@@b"))))
        assertEquals(ExternalPrincipal("stable-subject", "person", "user@example.test"),
            verify(token(claims.claim("email", "user@example.test").claim("name", "bad\nname"))))
    }

    @Test fun `rejects wrong or ambiguous recipients validity periods and nonces`() {
        val rejected = listOf(claims().issuer("other"), claims().audience("other"), claims().audience(listOf("client", "other")),
            claims().audience(listOf("client","other")).claim("azp","client"), claims().subject("x".repeat(256)),
            claims().claim("azp", "other"), claims().claim("nonce", "another-challenge"), claims().subject(""),
            claims().issueTime(null), claims().expirationTime(null), claims().expirationTime(Date.from(now.minusSeconds(1))),
            claims().issueTime(Date.from(now.plusSeconds(90))), claims().notBeforeTime(Date.from(now.plusSeconds(120))))
        for (input in rejected) assertEquals(401, assertThrows(ResponseStatusException::class.java) { verify(token(input)) }.statusCode.value())
    }

    @Test fun `only issuer public signing keys validate the ID token`() {
        val other = RSAKeyGenerator(2048).keyID("one").generate()
        assertThrows(ResponseStatusException::class.java) { verify(token(claims(), other)) }
        assertThrows(ResponseStatusException::class.java) { verify(PlainJWT(claims().build()).serialize()) }
        val encryptOnly = RSAKey.Builder(key.toPublicJWK()).keyUse(KeyUse.ENCRYPTION).build()
        val keys = JsonMapper.shared().readTree(JWKSet(encryptOnly).toString())
        assertFalse(OidcTokens.supports(keys))
        assertThrows(ResponseStatusException::class.java) { OidcTokens.verify(token(claims()), keys, "issuer", "client", "challenge") }
    }
}
