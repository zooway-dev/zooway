package org.zooway.control.accounts

import org.zooway.control.http.badInput

internal fun normalizedEmail(value: String): String? {
    val email = value.trim().lowercase()
    if (email.isEmpty()) return ""
    val at = email.indexOf('@')
    return email.takeIf { it.length <= 254 && at > 0 && at < it.lastIndex && at == it.lastIndexOf('@') &&
        it.none { c -> c.isWhitespace() || c.isISOControl() } }
}

internal class Contacts(val email: String? = null, val phone: String? = null, val code: String? = null) {
    fun emailValue(): String? = email?.let { normalizedEmail(it) ?: badInput("Invalid email address") }
    fun phoneValue(): String? = phone?.trim()?.also {
        if (it.isNotEmpty() && (it.length !in 3..16 || it[0] != '+' || it[1] !in '1'..'9' || it.drop(1).any { c -> c !in '0'..'9' }))
            badInput("Use an international phone number beginning with +")
    }
}

// Keep framework diagnostics from rendering credentials through data class or Map.toString().
internal class PasswordLogin(val login: String, val password: String)
