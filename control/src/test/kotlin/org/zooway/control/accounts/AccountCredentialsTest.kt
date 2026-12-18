package org.zooway.control.accounts

import org.zooway.control.accounts.auth.PasswordHashClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.test.util.ReflectionTestUtils

internal class AccountCredentialsTest {
    @Test fun `a missing password hash runs a real account-cost check and always rejects the login`() {
        val credentials = PasswordHashClient()
        val realPassword = "a registered test password"
        val realHash = credentials.hashPassword(realPassword)
        val checked = mutableListOf<Pair<String, Boolean>>()
        val observer = object : BCryptPasswordEncoder() {
            override fun matchesNonNull(rawPassword: String, encodedPassword: String): Boolean =
                super.matchesNonNull(rawPassword, encodedPassword).also { checked.add(encodedPassword to it) }
        }
        ReflectionTestUtils.setField(credentials, "encoder", observer)

        // Even a password that matches the public placeholder cannot authenticate a missing account.
        assertFalse(credentials.matchesPassword("missing-account-test-placeholder", null))
        assertFalse(credentials.matchesPassword("some incorrect password", ""))
        assertFalse(credentials.matchesPassword("some incorrect password", realHash))
        assertTrue(credentials.matchesPassword(realPassword, realHash))

        assertEquals(listOf(true, false, false, true), checked.map { it.second })
        assertEquals(listOf("12", "12", "12", "12"), checked.map { it.first.split('$')[2] })
    }
}
