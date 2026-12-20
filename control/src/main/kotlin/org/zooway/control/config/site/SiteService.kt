package org.zooway.control.config.site

import org.zooway.control.http.label
import org.springframework.stereotype.Service

internal data class PersonalModelUpdate(val defaultPersonalModels: List<String?>? = null)
internal data class SitePresetUpdate(val sitePreset: String? = null)

@Service
internal class SiteService(private val settings: SiteManager, private val defaults: PersonalModelsQuery) {
    fun site(signedIn: Boolean = false) = settings.site(signedIn)
    fun adminSite() = settings.adminSite()
    fun supportChannels(signedIn: Boolean) = settings.supportChannels(signedIn)

    fun sitePreset() = settings.sitePreset()

    fun savePreset(input: SitePresetUpdate): String {
        val preset = input.sitePreset ?: return sitePreset()
        settings.savePreset(preset)
        return preset
    }

    fun personalModels() = defaults.personalModels()

    fun savePersonalModels(input: PersonalModelUpdate): Map<String,Any> {
        input.defaultPersonalModels?.let { models ->
            settings.savePersonalModels(models.map { label(it.orEmpty(), 256) }.distinct().sorted())
        }
        return defaults.personalModels()
    }

    fun save(input: SiteUpdate): Map<String,Any?> {
        input.validate()
        return settings.saveSite(input)
    }
}
