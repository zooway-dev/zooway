package org.zooway.control.config.site

import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.http.badInput
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

@Component
internal class SiteManager(private val config: SystemConfigRepo, private val audit: OperatorAuditRepo) {
    fun site() = config.site()

    @Transactional
    fun savePersonalModels(models: List<String>) {
        if (!config.savePersonalModels(models, PERSONAL_MODEL_OPTIONS))
            badInput("请只选择已上架、有可用接入点且不限定客户组或合同标签的模型。")
        audit.change("site.personal_models_updated","platform_settings","1",mapOf("models" to models))
    }

    @Transactional
    fun saveSite(input: SiteUpdate): Map<String,Any?> {
        config.patchSite(mapOf("siteNameCustomized" to true, "siteName" to input.siteName, "siteSubtitle" to input.siteSubtitle,
            "logoUrl" to input.logoUrl, "faviconUrl" to input.faviconUrl, "footerText" to input.footerText,
            "termsUrl" to input.termsUrl, "privacyUrl" to input.privacyUrl, "supportUrl" to input.supportUrl))
        val saved = config.site()
        audit.change("site.settings_updated","platform_settings","1",mapOf("siteName" to saved["siteName"]))
        return saved
    }
}
