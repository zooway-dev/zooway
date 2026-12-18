package org.zooway.gateway.customerconcurrency

import org.zooway.common.concurrency.CustomerConcurrencyLimit
import java.util.UUID

internal data class CustomerConcurrencyAccess(val keyId: UUID?, val rules: CustomerConcurrencyRules?)

/** Built once per account snapshot; looking up one caller never enumerates other teams or their model keys. */
internal class CustomerConcurrencyRules(rows: List<CustomerConcurrencyLimit>) {
    private val scopes = rows.groupBy { it.scope() }.mapValues { (_, rules) -> rules.associateBy { it.target() } }

    fun request(keyId: UUID?, publicModel: String) = listOfNotNull(
        scopes["team"]?.get(null), keyId?.let { scopes["api_key"]?.get(it.toString()) }, scopes["public_model"]?.get(publicModel),
    )

    fun endpoint(endpoint: String) = listOfNotNull(scopes["endpoint"]?.get(endpoint))
}
