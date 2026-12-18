package org.zooway.control.publishing

import org.zooway.common.access.ModelApiProbe
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.http.ControlProblem
import org.zooway.control.publishing.address.ModelApiAddressCheck
import org.zooway.control.publishing.address.ModelApiAddressService
import java.net.URI
import java.net.URISyntaxException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

internal data class ModelApiAddressView(val baseUrl: String)

@Service
internal class ModelApiAddressFacade(
    private val address: ModelApiAddressService,
    private val credentials: AccountCredentialsService,
) {
    fun current() = ModelApiAddressView(address.baseUrl())

    fun save(value: String?): ModelApiAddressView {
        if (value == null) return current()
        val base = normalizedModelApiBase(value)
        address.save(base)
        return ModelApiAddressView(base)
    }

    fun check(origin: String?): ModelApiAddressCheck {
        val target = modelApiCheckUrl(current().baseUrl, origin)
        return address.check(target, credentials::confirmsModelApi)
    }
}

internal fun normalizedModelApiBase(value: String): String {
    val uri = parseAddress(value, "baseUrl")
    val normalized = uri.toASCIIString().removeSuffix("/") + "/"
    if (normalized.length > 2048) invalidAddress("baseUrl")
    return normalized
}

internal fun modelApiCheckUrl(base: String, origin: String?): URI {
    val prefix = URI.create(base)
    if (prefix.isAbsolute) return prefix.resolve(ModelApiProbe.RESOURCE)
    if (origin == null) throw ControlProblem(HttpStatus.BAD_REQUEST, "MODEL_API_ORIGIN_REQUIRED", "origin",
        "Supply the public site origin to check a site-relative model API base.")
    val site = parseAddress(origin, "origin")
    if (!site.isAbsolute || site.rawPath !in setOf("", "/")) invalidAddress("origin")
    return site.resolve(prefix).resolve(ModelApiProbe.RESOURCE)
}

private fun parseAddress(value: String, field: String): URI {
    val text = value.trim()
    if (text.isEmpty() || text.length > 2048 || text.startsWith("//")) invalidAddress(field)
    val uri = try { URI(text) } catch (_: URISyntaxException) { invalidAddress(field) }
    if (uri.isOpaque || uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) invalidAddress(field)
    if (uri.isAbsolute) {
        if (uri.scheme.lowercase() !in setOf("http", "https") || uri.host == null ||
            uri.rawAuthority.endsWith(':') || uri.port != -1 && uri.port !in 1..65535) invalidAddress(field)
    } else if (!text.startsWith('/')) invalidAddress(field)
    val path = uri.path
    if ("//" in path || path.count { it == '/' } != uri.rawPath.count { it == '/' } ||
        path.any { it.isISOControl() || it in "\\%?#" } || path.split('/').any { it == "." || it == ".." }) invalidAddress(field)
    return uri
}

private fun invalidAddress(field: String): Nothing = throw ControlProblem(HttpStatus.BAD_REQUEST,
    if (field == "origin") "MODEL_API_ORIGIN_INVALID" else "MODEL_API_BASE_INVALID", field,
    if (field == "origin") "Expected an HTTP(S) site origin with no path, credentials, query or fragment."
    else "Expected a site-relative path or an absolute HTTP(S) base URL with no credentials, query, fragment or parent segments.")
