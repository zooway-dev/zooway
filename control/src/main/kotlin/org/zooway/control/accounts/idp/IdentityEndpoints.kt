package org.zooway.control.accounts.idp

import org.zooway.control.http.badInput
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/** Both transports check the same origins and every resolved address before opening a socket. */
@Component
internal class IdentityEndpoints(env: Environment) {
    private val origins = entries(env, "ZOOWAY_IDP_ALLOWED_ORIGINS").map { value ->
        val uri = absoluteIdentityUri(value)
        require(uri.scheme in setOf("https","ldaps") && uri.rawPath in setOf("", "/") && uri.rawQuery == null) {
            "ZOOWAY_IDP_ALLOWED_ORIGINS requires exact HTTPS or LDAPS origins"
        }
        origin(uri)
    }.toSet()
    private val privateAddresses = entries(env, "ZOOWAY_IDP_PRIVATE_ADDRESSES").map {
        require(literal(it)) { "Use exact IP addresses for ZOOWAY_IDP_PRIVATE_ADDRESSES" }
        InetAddress.getByName(it)
    }.toSet()

    fun https(value: String): URI = endpoint(value, "https")
    fun ldaps(value: String): URI = endpoint(value, "ldaps")

    private fun endpoint(value: String, scheme: String): URI {
        val uri = absoluteIdentityUri(value)
        if (uri.scheme != scheme || origin(uri) !in origins) badInput("Identity provider origin is not approved for this deployment.")
        val host = uri.host.removeSurrounding("[", "]")
        if (literal(host) && !allowed(InetAddress.getByName(host))) badInput("Identity provider address is not approved.")
        return uri
    }

    fun checkedAddresses(resolved: Array<InetAddress>): List<InetAddress> {
        val addresses = resolved.toList()
        if (addresses.isEmpty() || addresses.any { !allowed(it) }) throw UnknownHostException("Unapproved identity provider address")
        return addresses
    }

    private fun allowed(address: InetAddress): Boolean {
        val ip = address.address
        val first = ip[0].toInt() and 255
        val second = ip[1].toInt() and 255
        val third = ip[2].toInt() and 255
        if (address.isAnyLocalAddress || address.isLinkLocalAddress || address.isMulticastAddress || address in infrastructureAddresses) return false
        if (ip.size == 4) {
            if (first == 0 || first >= 224) return false
            val reserved = (first == 100 && second in 64..127) || (first == 198 && second in 18..19) ||
                (first == 192 && second == 0 && third in setOf(0,2)) || (first == 198 && second == 51 && third == 100) ||
                (first == 203 && second == 0 && third == 113)
            if (reserved) return address in privateAddresses
        }
        if (ip.size == 16 && first !in 0x20..0x3f && !address.isLoopbackAddress && (first and 0xfe) != 0xfc) return false
        if (ip.size == 16 && first == 0x20 && (second == 2 ||
                second == 1 && third == 0 && ip[3].toInt() == 0)) return false
        if (address.isLoopbackAddress || address.isSiteLocalAddress || (ip.size == 16 && (first and 0xfe) == 0xfc))
            return address in privateAddresses
        return true
    }

    companion object {
        private val infrastructureAddresses = setOf("100.100.100.200","168.63.129.16","fd00:ec2::254").map(InetAddress::getByName).toSet()
        private fun entries(env: Environment, name: String) =
            env.getProperty(name,"").split(',').map(String::trim).filter(String::isNotEmpty)
        private fun literal(value: String): Boolean = value.isNotEmpty() &&
            (value.all { it in '0'..'9' || it == '.' } || (':' in value && value.all { it.lowercaseChar() in "0123456789abcdef:." }))
        private fun origin(uri: URI) = Triple(uri.scheme, uri.host.lowercase(), when {
            uri.port != -1 -> uri.port
            uri.scheme == "https" -> 443
            else -> 636
        })
    }
}

internal fun absoluteIdentityUri(value: String): URI {
    if (value.length !in 1..2048 || value.any { it.isISOControl() || it == '\\' }) badInput("Invalid identity provider URI.")
    val uri = try { URI(value) } catch (_: Exception) { badInput("Invalid identity provider URI.") }
    if (uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawFragment != null || '%' in uri.host ||
        uri.port == 0 || uri.port > 65535) badInput("Invalid identity provider URI.")
    return uri
}
