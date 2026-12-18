package org.zooway.control.accounts.operator

import org.zooway.common.access.*
import org.zooway.control.audit.OperatorAuditRepo
import java.net.URI
import org.springframework.stereotype.Service

@Service
internal class OperatorSessionAccessService(private val operators: OperatorQuery, private val audit: OperatorAuditRepo) {
    fun grants(query: OperatorGrantLookup): Set<String> = operators.grants(query)

    fun denied(requestId: String, event: OperatorDenial) {
        // The Gateway rejects before MVC supplies a safe route template. A redeemable code can also be percent-encoded.
        val path = runCatching { URI(event.path).path }.getOrNull().orEmpty()
        val redemptions = path.indexOf("/redemptions/")
        val route = when {
            redemptions < 0 || path.substring(redemptions) == "/redemptions/batch" -> path
            path.trimEnd('/').endsWith("/revoke") -> path.take(redemptions) + "/redemptions/{code}/revoke"
            else -> path.take(redemptions) + "/redemptions/{code}"
        }
        audit.denied(event.userId, event.login, requestId, event.method, route.take(512),
            event.sourceIp.takeIf { IpNetwork.literal(it) != null }.orEmpty())
    }
}
