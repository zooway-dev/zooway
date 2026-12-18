package org.zooway.gateway.access

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.BusinessPool
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal fun HttpHeaders.businessId(): String? {
    val values = this[BusinessPool.HEADER] ?: return null
    return values.singleOrNull()?.takeIf(BusinessPool::validBusinessId)
        ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected one valid X-Business-Id")
}

internal data class SelectedBusinessPool(val source: BusinessPool?, val endpoints: List<String>)

/** Compile the scope lookups once when a Gateway installs its authorization snapshot. */
internal class BusinessPools(pools: List<BusinessPool>, preferences: List<org.zooway.common.access.BusinessPoolGrants.Preference> = emptyList()) {
    private val grants = org.zooway.common.access.BusinessPoolGrants(pools, preferences)

    fun select(model: String, api: String, client: AccessSnapshot.Client, business: String?): SelectedBusinessPool? =
        grants.select(model, api, client.teamId(), client.groupId(), business)?.let { SelectedBusinessPool(it.source(), it.endpoints()) }
}
