package org.zooway.control.catalog.channel

import org.zooway.control.catalog.CARD_COLUMNS
import org.zooway.control.catalog.CREDENTIAL_METADATA
import org.zooway.control.catalog.PublishedEndpoint
import org.zooway.control.catalog.catalogId
import org.zooway.control.catalog.catalogRead
import org.zooway.control.catalog.catalogRow
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

private const val MODELS_WITH_VENDOR = """catalog_model m LEFT JOIN
    (SELECT id AS vendor_key, name AS vendor_name FROM catalog_vendor WHERE NOT deleted) v ON v.vendor_key=m.vendor_id"""

@Service
internal class CatalogAdminQuery(private val db: JdbcTemplate, transactions: TransactionTemplate) {
    private val snapshot = catalogRead(transactions)

    private fun list(kind: String): List<Map<String, Any?>> {
        return snapshot.execute { read(kind, null) }
    }

    fun page(kind: String, page: Int?, size: Int?, q: String?): Any {
        if (page == null && size == null && q == null) return list(kind)
        val number = page ?: 1
        val limit = size ?: 50
        if (number < 1 || limit !in 1..200 || (q?.length ?: 0) > 256) badInput("Invalid catalog page or search")
        return snapshot.execute {
            val (table, key) = tableAndKey(kind)
            val values = if (q.isNullOrBlank()) emptyArray() else arrayOf(q.trim())
            val where = catalogSearch(kind, key, values.isNotEmpty())
            val total = db.queryForObject("SELECT count(*) FROM $table WHERE NOT deleted$where", Long::class.java, *values)!!
            mapOf("items" to read(kind, null, where, values, limit, (number - 1L) * limit), "total" to total,
                "page" to number, "size" to limit)
        }
    }

    private fun tableAndKey(kind: String) = when (kind) {
        "vendors" -> "catalog_vendor" to "id"
        "providers" -> "catalog_provider" to "id"
        "models" -> MODELS_WITH_VENDOR to "id"
        "endpoints" -> "catalog_endpoint" to "id"
        "publications" -> "catalog_publication" to "public_model"
        else -> missing()
    }

    private fun catalogSearch(kind: String, key: String, search: Boolean): String {
        if (!search) return ""
        val extra = when (kind) {
            "vendors", "providers" -> "name"
            "models" -> "display_name,model_code,vendor_id,vendor_name"
            "endpoints" -> "model_id,provider_id,upstream_model,provider_endpoint_id"
            else -> "model_id"
        }
        return " AND position(lower(?) in lower(concat_ws(' ',$key,$extra)))>0"
    }

    fun detail(kind: String, id: String): Map<String, Any?> {
        return snapshot.execute { read(kind, catalogId(id)).singleOrNull() } ?: missing()
    }

    private fun read(kind: String, id: String?, where: String = "", search: Array<String> = emptyArray(),
                     size: Int? = null, offset: Long = 0): List<Map<String, Any?>> {
        val key = if (kind == "publications") "public_model" else "id"
        val query = when (kind) {
            "vendors" -> """SELECT id,name,nullif(description,'') AS description,nullif(logo_url,'') AS "logoUrl" FROM catalog_vendor"""
            "providers" -> """SELECT id,name,nullif(description,'') AS description,nullif(base_url,'') AS "baseUrl",nullif(api_key_env,'') AS "apiKeyEnv",outbound,
                CASE WHEN credential_version<>'' THEN 'managed' WHEN api_key_env<>'' THEN 'env' ELSE 'none' END AS "credentialMode",
                $CREDENTIAL_METADATA FROM catalog_provider"""
            "models" -> """SELECT m.id, m.vendor_id AS "vendorId", v.vendor_name AS "vendorName", $CARD_COLUMNS FROM $MODELS_WITH_VENDOR"""
            "endpoints" -> """SELECT id,provider_id AS "providerId",model_id AS "modelId",nullif(upstream_model,'') AS "upstreamModel",
                nullif(provider_endpoint_id,'') AS "providerEndpointId",protocols,enabled,nullif(profile,'') AS profile,request_profiles AS "requestProfiles",
                protocol_conversions AS "protocolConversions", approved_protocols AS "approvedProtocols", validation_status AS "validationStatus",
                nullif(validation_error,'') AS "validationError",capability_support AS "capabilitySupport",
                request_stream_usage AS "requestStreamUsage",nullif(api_key_env,'') AS "apiKeyEnv",outbound,
                CASE WHEN credential_version<>'' THEN 'managed' WHEN api_key_env<>'' THEN 'env' ELSE 'inherit' END AS "credentialMode",
                $CREDENTIAL_METADATA,
                batch_timeout_release_concurrency AS "batchTimeoutReleaseConcurrency" FROM catalog_endpoint"""
            "publications" -> """SELECT public_model AS "publicModel",model_id AS "modelId",active,guest_visible AS "guestVisible",
                guest_price_mode AS "guestPriceMode",group_ids AS "groupIds",contract_tags AS "contractTags",request_profiles AS "requestProfiles",
                api_endpoints AS "apiEndpoints" FROM catalog_publication"""
            else -> missing()
        }
        // Dated snapshots and editions can share the entire base model name.
        val exactName = kind == "models" && search.isNotEmpty()
        val order = if (exactName) "(lower(m.display_name)=lower(?)) DESC, $key" else key
        val args = listOfNotNull<Any>(id) + search.toList() + (if (exactName) search.toList() else emptyList()) +
            if (size == null) emptyList() else listOf(size, offset)
        val rows = db.query(query + " WHERE NOT deleted" + (if (id == null) "" else " AND $key=?") + where +
            " ORDER BY $order" + if (size == null) "" else " LIMIT ? OFFSET ?",
            { row, _ -> catalogRow(row) }, *args.toTypedArray())
        if (kind != "publications" || rows.isEmpty()) return rows
        val selected = if (id != null || size != null) rows.map { it["publicModel"] } else emptyList()
        val byPublication = if (selected.isEmpty()) "" else "AND l.public_model IN (${selected.joinToString { "?" }}) "
        val links = db.query("""SELECT l.public_model,l.endpoint_id,l.public_quote FROM catalog_publication_endpoint l
            JOIN catalog_endpoint e ON e.id=l.endpoint_id WHERE NOT l.deleted AND NOT e.deleted """ +
            byPublication + "ORDER BY l.public_model,l.route_order,l.endpoint_id", { r, _ ->
            r.getString(1) to PublishedEndpoint(r.getString(2), r.getBoolean(3))
        }, *selected.toTypedArray()).groupBy({ it.first }, { it.second })
        return rows.map { it + ("endpoints" to links[it["publicModel"]].orEmpty()) }
    }
}
