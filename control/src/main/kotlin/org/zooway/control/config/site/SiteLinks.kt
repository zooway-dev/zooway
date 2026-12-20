package org.zooway.control.config.site

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import java.net.URI

private val clientSchemes = setOf("dingtalk", "feishu", "lark", "msteams", "wxwork", "slack", "tg")

internal fun validateSiteUrl(value: String): URI {
    fun invalid(): Nothing = badInput(uiText("site.url"))
    if (value.length > 2048 || '\\' in value || value.any(Char::isISOControl)) invalid()
    val uri = try { URI(value) } catch (_: java.net.URISyntaxException) { invalid() }
    if (listOfNotNull(uri.authority,uri.path,uri.query,uri.fragment).any { '\\' in it || it.any(Char::isISOControl) }) invalid()
    if (value.startsWith("/") && !value.startsWith("//") && uri.rawAuthority == null && !uri.path.startsWith("//")) return uri
    if (uri.scheme?.lowercase() !in setOf("https","http") || uri.host == null || uri.userInfo != null) invalid()
    return uri
}

internal fun validateSupportLink(value: String) {
    fun invalid(): Nothing = badInput(uiText("site.channels.link"))
    if (value.length > 2048) invalid()
    val uri = try { URI(value) } catch (_: java.net.URISyntaxException) { invalid() }
    val target = uri.schemeSpecificPart ?: invalid()
    if ('\\' in target || target.any(Char::isISOControl) || uri.fragment.orEmpty().any(Char::isISOControl)) invalid()
    when (uri.scheme?.lowercase()) {
        "https", "http" -> validateSiteUrl(value)
        "mailto" -> {
            val address = target.substringBefore('?')
            if (address.startsWith('/') || address.indexOf('@') !in 1 until address.lastIndex ||
                address.count { it == '@' } != 1 || address.any(Char::isWhitespace)) invalid()
        }
        in clientSchemes -> if (uri.rawAuthority.isNullOrBlank() || uri.rawUserInfo != null) invalid()
        else -> invalid()
    }
}
