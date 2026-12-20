package org.zooway.control.config.site

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput

internal data class SiteUpdate(val siteName: String? = null, val siteSubtitle: String? = null,
    val logoUrl: String? = null, val faviconUrl: String? = null, val footerText: String? = null,
    val termsUrl: String? = null, val privacyUrl: String? = null, val supportUrl: String? = null,
    val tenantGuideUrl: String? = null, val hideTenantGuide: Boolean? = null,
    val supportChannels: List<SupportChannel?>? = null) {
    fun validate() {
        if (siteName != null && siteName.isBlank()) badInput(uiText("site.name"))
        listOf(siteName to 120,siteSubtitle to 240,footerText to 1000).forEach { (text,limit) ->
            if (text != null && (text.length > limit || text.any(Char::isISOControl))) badInput(uiText("site.text"))
        }
        listOfNotNull(logoUrl,faviconUrl,termsUrl,privacyUrl,supportUrl,tenantGuideUrl)
            .filter(String::isNotEmpty).forEach { validateSiteUrl(it) }
        supportChannels?.let(::validateSupportChannels)
    }
}
