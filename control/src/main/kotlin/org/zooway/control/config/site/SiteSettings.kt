package org.zooway.control.config.site

import org.zooway.control.http.badInput
import java.net.URI

internal data class SiteUpdate(val siteName: String? = null, val siteSubtitle: String? = null,
    val logoUrl: String? = null, val faviconUrl: String? = null, val footerText: String? = null,
    val termsUrl: String? = null, val privacyUrl: String? = null, val supportUrl: String? = null) {
    fun validate() {
        if (siteName != null && siteName.isBlank()) badInput("站点名称不能为空。")
        listOf(siteName to 120,siteSubtitle to 240,footerText to 1000).forEach { (text,limit) ->
            if (text != null && (text.length > limit || text.any(Char::isISOControl))) badInput("站点文字过长或含有控制字符。")
        }
        listOfNotNull(logoUrl,faviconUrl,termsUrl,privacyUrl,supportUrl).filter(String::isNotEmpty).forEach(::validateSiteUrl)
    }
}

private fun validateSiteUrl(value: String) {
    fun invalid(): Nothing = badInput("站点链接须使用 http、https 或以一个 / 开头的站内路径。")
    if (value.length > 2048 || '\\' in value || value.any(Char::isISOControl)) invalid()
    val uri = try { URI(value) } catch (_: java.net.URISyntaxException) { invalid() }
    if (listOfNotNull(uri.authority,uri.path,uri.query,uri.fragment).any { '\\' in it || it.any(Char::isISOControl) }) invalid()
    if (value.startsWith("/") && !value.startsWith("//") && uri.rawAuthority == null && !uri.path.startsWith("//")) return
    if (uri.scheme?.lowercase() !in setOf("https","http") || uri.host == null || uri.userInfo != null) invalid()
}
