package org.zooway.common.credentials

import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CredentialKeyringTest {
    private val first = ByteArray(32) { it.toByte() }
    private val second = ByteArray(32) { (it + 1).toByte() }
    private val old = CredentialKeyring.parse(HexFormat.of().formatHex(first))
    private val ring = CredentialKeyring.parse("v2:" + Base64.getEncoder().encodeToString(second) + ",v1:" + HexFormat.of().formatHex(first))

    @Test fun `GCM authenticates the type ID and version and uses a new IV for each seal`() {
        val token = "test-managed-token"
        val envelope = ring.seal("provider", "same", token)
        val next = ring.seal("provider", "same", token)
        assertEquals("v2", envelope.version())
        val opener = ring.verify("v2", ring.keyCheck("v2"))
        assertEquals("test-managed-token", opener.open("provider", "same", next))
        assertNotEquals(envelope.ciphertext(), next.ciphertext())
        assertEquals(token, opener.open("provider", "same", envelope))
        assertThrows(IllegalArgumentException::class.java) { opener.open("endpoint", "same", envelope) }
        assertThrows(IllegalArgumentException::class.java) { opener.open("provider", "other", envelope) }
        val packed = Base64.getDecoder().decode(envelope.ciphertext())
        assertEquals(token.toByteArray().size + 12 + 16, packed.size)
        packed[packed.lastIndex] = (packed.last().toInt() xor 1).toByte()
        val altered = SealedCredential("v2", Base64.getEncoder().encodeToString(packed))
        assertThrows(IllegalArgumentException::class.java) { opener.open("provider", "same", altered) }
        val alias = CredentialKeyring.parse("other:" + HexFormat.of().formatHex(second))
        assertThrows(IllegalArgumentException::class.java) {
            alias.verify("other", ring.keyCheck("v2")).open("provider", "same", SealedCredential("other", envelope.ciphertext()))
        }
    }

    @Test fun `the registered key fingerprint distinguishes wrong bytes from an absent version`() {
        val oldEnvelope = old.seal("endpoint", "ep", "previous")
        assertEquals("v1", oldEnvelope.version())
        val check = old.keyCheck("v1")
        assertEquals(check, ring.keyCheck("v1"))
        assertEquals("previous", ring.verify("v1", check).open("endpoint", "ep", oldEnvelope))
        val wrong = CredentialKeyring.parse("v1:" + Base64.getEncoder().encodeToString(second))
        val mismatch = assertThrows(IllegalArgumentException::class.java) { wrong.verify("v1", check) }
        assertTrue(mismatch.message!!.contains("does not match"))
        val absent = CredentialKeyring.parse(null)
        assertTrue(assertThrows(IllegalArgumentException::class.java) { absent.verify("v1", check) }.message!!.contains("Missing"))
        assertTrue(assertThrows(IllegalArgumentException::class.java) { absent.seal("provider", "p", "short") }.message!!.contains("init-env"))
        assertEquals("SealedCredential[redacted]", oldEnvelope.toString())
    }

    @Test fun `bad config messages omit key material and short secrets never expose a character`() {
        val raw = Base64.getEncoder().encodeToString(first)
        for (config in listOf("v1:$raw,v1:$raw", "$raw,", "v1:short", ":$raw", "v1:$raw,v2:")) {
            val error = assertThrows(IllegalArgumentException::class.java) { CredentialKeyring.parse(config) }
            assertFalse(error.message!!.contains(raw))
            assertFalse(error.message!!.contains("short"))
        }
        for (length in 0..8) assertEquals("****", CredentialKeyring.mask("x".repeat(length)))
        assertEquals("abcd****fghi", CredentialKeyring.mask("abcdefghi"))
        val expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("token".toByteArray())).take(16)
        assertEquals(expected, CredentialKeyring.fingerprint("token"))
        for (name in listOf("ZOOWAY_CREDENTIAL_KEY", "zooway_credential_key", "zooway.credential-key"))
            assertTrue(CredentialKeyring.isReservedReference(name))
        assertFalse(CredentialKeyring.isReservedReference("PROVIDER_API_KEY"))
    }
}
