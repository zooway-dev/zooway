package org.zooway.control.config.site

import org.zooway.common.i18n.uiText
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.http.badInput
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

private val sitePresets = setOf("internal", "b2b", "b2c", "solo", "full", "")

@Component
internal class SiteManager(private val config: SystemConfigRepo, private val audit: OperatorAuditRepo) {
    fun site(signedIn: Boolean) = config.site(signedIn)
    fun adminSite() = config.adminSite()
    fun supportChannels(signedIn: Boolean) = config.supportChannels(signedIn)

    // Older installations have no preset. Leave unrecognized values from a newer version intact.
    fun sitePreset() = config.sitePreset()?.takeIf { it in sitePresets }.orEmpty()

    @Transactional
    fun savePreset(preset: String) {
        // A legacy client may echo the stored choice. Do not restore it over a concurrent change.
        if (preset == "solo") {
            if (sitePreset() == preset) return
            badInput(uiText("site.preset"))
        }
        if (preset !in sitePresets) badInput(uiText("site.preset"))
        val change = mapOf("sitePreset" to preset)
        config.patchSite(change)
        audit.change("site.preset_updated", "platform_settings", "1", change)
    }

    @Transactional
    fun savePersonalModels(models: List<String>) {
        if (!config.savePersonalModels(models, PERSONAL_MODEL_OPTIONS))
            badInput(uiText("site.models"))
        audit.change("site.personal_models_updated","platform_settings","1",mapOf("models" to models))
    }

    @Transactional
    fun saveSite(input: SiteUpdate): Map<String,Any?> {
        config.patchSite(mapOf("siteNameCustomized" to input.siteName?.let { true },
            "siteName" to input.siteName, "siteSubtitle" to input.siteSubtitle,
            "logoUrl" to input.logoUrl, "faviconUrl" to input.faviconUrl, "footerText" to input.footerText,
            "termsUrl" to input.termsUrl, "privacyUrl" to input.privacyUrl, "supportUrl" to input.supportUrl,
            "tenantGuideUrl" to input.tenantGuideUrl, "hideTenantGuide" to input.hideTenantGuide,
            "supportChannels" to input.supportChannels))
        val saved = config.adminSite()
        val summary = buildMap {
            put("siteName", saved["siteName"])
            input.supportChannels?.let { put("supportChannelCount", it.size) }
        }
        audit.change("site.settings_updated","platform_settings","1",summary)
        return saved
    }
}
