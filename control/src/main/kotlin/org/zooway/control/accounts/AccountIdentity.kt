package org.zooway.control.accounts

import org.zooway.common.access.WebSession
import org.zooway.control.http.unauthorized
import jakarta.servlet.http.HttpServletRequest
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import org.springframework.http.HttpHeaders

internal fun credentialDigest(value: String): String = HexFormat.of().formatHex(
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
)

internal fun HttpServletRequest.bearer(headerName: String = HttpHeaders.AUTHORIZATION): String {
    val values = getHeaders(headerName).asSequence().toList()
    val header = values.singleOrNull() ?: unauthorized()
    if (!header.startsWith("Bearer ", ignoreCase = true)) unauthorized()
    return header.substring(7).takeIf { it.isNotBlank() && it.length <= 512 } ?: unauthorized()
}

internal data class OperatorIdentity(val userId: UUID, val login: String, val permissions: Set<String>, val epoch: Long = 0L) {
    val catalog get() = "catalog" in permissions
    val accounts get() = "accounts" in permissions
    fun sessionDetails(): Map<String, Any> = mapOf("userId" to userId, "login" to login, "catalog" to catalog,
        "accounts" to accounts, "permissions" to permissions)
}

internal fun HttpServletRequest.operator(): OperatorIdentity =
    getAttribute(OperatorIdentity::class.java.name) as? OperatorIdentity ?: unauthorized()

internal fun WebSession.operator() = OperatorIdentity(userId, login, permissions, operatorEpoch)

private val random = SecureRandom()

internal fun newSecret(prefix: String): String = prefix + Base64.getUrlEncoder().withoutPadding()
    .encodeToString(ByteArray(32).also(random::nextBytes))
