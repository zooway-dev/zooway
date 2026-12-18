package org.zooway.control.catalog.publication

import org.zooway.control.http.badInput

internal data class ModelFilter(
    val q: String? = null, val vendorId: String? = null, val category: String? = null,
    val inputModality: String? = null, val outputModality: String? = null, val capability: String? = null,
    val tag: String? = null, val lifecycle: String? = null, val page: Int = 0, val size: Int = 20,
    val vendorIds: List<String> = emptyList(), val capabilities: List<String> = emptyList(),
    val modalities: List<String> = emptyList(), val protocols: List<String> = emptyList(),
    val minContext: Long? = null, val sort: String = "recommended", val byPublication: Boolean = false,
) {
    fun validatePage() {
        if (page < 0 || size !in 1..100 || (minContext ?: 0) < 0 ||
            sort !in setOf("recommended", "newest", "price_asc", "context_desc")) badInput("Invalid catalog page, context or sort")
    }
}
