package org.zooway.control.accounts.auth

import org.zooway.control.http.badInput
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Component

// Precomputed at the same cost as account passwords. A missing account still pays for one BCrypt match.
private const val MISSING_ACCOUNT_HASH = "\$2b\$12\$ztCRIQQIW1VeJxwFLOecRe2yGfanoiY5IODLt2.SFYpI5n62X/RlS"

@Component
internal class PasswordHashClient {
    private val encoder = BCryptPasswordEncoder(12)

    private fun validatePassword(password: String) {
        if (password.length < 12 || password.toByteArray(Charsets.UTF_8).size > 72 || '\u0000' in password)
            badInput("Password must be at least 12 characters and at most 72 UTF-8 bytes")
    }

    fun hashPassword(password: String): String {
        validatePassword(password)
        return encoder.encode(password)!!
    }

    fun importPassword(password: String, dryRun: Boolean): String {
        if (!dryRun) return hashPassword(password)
        validatePassword(password)
        // The organization preview rolls back its provisional rows. This value can never authenticate via BCrypt.
        return "!import-preview"
    }

    fun matchesPassword(password: String, hash: String?): Boolean {
        if (password.toByteArray().size > 72 || '\u0000' in password) return false
        val usable = !hash.isNullOrEmpty()
        return encoder.matches(password, if (usable) hash else MISSING_ACCOUNT_HASH) && usable
    }
}
