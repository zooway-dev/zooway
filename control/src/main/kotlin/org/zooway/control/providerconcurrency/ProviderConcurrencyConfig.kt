package org.zooway.control.providerconcurrency

import org.zooway.control.http.validationMessage
import com.fasterxml.jackson.annotation.JsonAnySetter
import org.zooway.control.http.badInput
import tools.jackson.databind.JsonNode

internal data class ProviderConcurrencyConfig(val total: Int? = null, val basePercent: Int? = null, val grantPercent: Int? = null,
                                             val endpoints: List<String>? = null, val liveUsage: Map<String, Any?>? = null) {
    @JsonAnySetter
    fun unknown(field: String, @Suppress("UNUSED_PARAMETER") value: JsonNode?) {
        badInput(validationMessage("field.concurrency", field))
    }
}
