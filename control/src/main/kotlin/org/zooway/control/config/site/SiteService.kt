package org.zooway.control.config.site

import org.zooway.control.http.label
import org.springframework.stereotype.Service

internal data class PersonalModelUpdate(val defaultPersonalModels: List<String?>? = null)

@Service
internal class SiteService(private val settings: SiteManager, private val defaults: PersonalModelsQuery) {
    fun site() = settings.site()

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
