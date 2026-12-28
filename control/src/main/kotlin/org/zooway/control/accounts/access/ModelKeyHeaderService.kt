package org.zooway.control.accounts.access

import org.zooway.common.access.ModelKeyHeaders
import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.http.ControlProblem
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

@Service
internal class ModelKeyHeaderService(private val config: SystemConfigRepo, private val catalog: CatalogRevisionManager) {
    data class Update(val additionalHeaders: List<String?>? = null)

    data class Settings(val requiredHeaders: List<String>, val additionalHeaders: List<String>)

    fun current() = Settings(ModelKeyHeaders.required, config.additionalKeyHeaders())

    fun update(change: Update): Settings {
        val input = change.additionalHeaders ?: return current()
        val extra = try { ModelKeyHeaders.normalize(input) } catch (failure: IllegalArgumentException) {
            throw ControlProblem(HttpStatus.BAD_REQUEST, "MODEL_KEY_HEADER_INVALID", "additionalHeaders", checkNotNull(failure.message))
        }
        catalog.updateKeyHeaders { config.patchSite(mapOf("additionalKeyHeaders" to extra)) }
        return Settings(ModelKeyHeaders.required, extra)
    }
}
