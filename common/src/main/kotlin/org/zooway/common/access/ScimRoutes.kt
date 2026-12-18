package org.zooway.common.access

import org.zooway.common.config.ADMIN_API_PREFIX
import java.util.UUID

const val SCIM_BASE = "$ADMIN_API_PREFIX/scim/v2"
const val SCIM_MEDIA = "application/scim+json"
const val SCIM_USER = "urn:ietf:params:scim:schemas:core:2.0:User"
const val SCIM_GROUP = "urn:ietf:params:scim:schemas:core:2.0:Group"

fun scimPath(raw: String) = raw == SCIM_BASE || raw.startsWith("$SCIM_BASE/")

/** Only these versioned machine endpoints accept the original source bearer through Gateway. */
fun scimRouteStatus(method: String, raw: String): Int {
    if (!raw.startsWith("$SCIM_BASE/")) return 404
    val parts = raw.substring(SCIM_BASE.length + 1).split('/')
    if (parts.size !in 2..3) return 404
    val source = parts[0]
    if (source.length !in 1..128 || source in setOf(".", "..") ||
        source.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it !in "._-" }) return 404
    val id = parts.getOrNull(2)
    val allowed = when (parts[1]) {
        "Users", "Groups" -> {
            if (id != null && (id.length != 36 || runCatching { UUID.fromString(id).toString() }.getOrNull()?.equals(id, true) != true)) return 404
            if (id == null) method == "GET" || method == "POST" else method in setOf("GET", "PUT", "PATCH", "DELETE")
        }
        "ServiceProviderConfig" -> { if (id != null) return 404; method == "GET" }
        "Schemas" -> { if (id != null && id !in setOf(SCIM_USER, SCIM_GROUP)) return 404; method == "GET" }
        "ResourceTypes" -> { if (id != null && id !in setOf("User", "Group")) return 404; method == "GET" }
        else -> return 404
    }
    return if (allowed) 200 else 405
}

fun scimError(status: Int, message: String, type: String? = null): Map<String, Any> =
    buildMap {
        put("schemas", listOf("urn:ietf:params:scim:api:messages:2.0:Error"))
        put("status", status.toString())
        put("detail", message)
        if (type != null) put("scimType", type)
    }
