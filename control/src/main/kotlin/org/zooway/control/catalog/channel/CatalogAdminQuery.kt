package org.zooway.control.catalog.channel

import org.zooway.common.i18n.uiText
import org.zooway.control.catalog.CatalogModel
import org.zooway.control.catalog.names
import org.zooway.control.catalog.CARD_COLUMNS
import org.zooway.control.catalog.CREDENTIAL_METADATA
import org.zooway.control.catalog.CatalogLabels
import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.catalog.PublishedEndpoint
import org.zooway.control.catalog.catalogId
import org.zooway.control.catalog.catalogIdTaken
import org.zooway.control.catalog.catalogRead
import org.zooway.control.catalog.catalogRow
import org.zooway.control.catalog.protocolSupport
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.missing
import org.zooway.control.http.validationMessage
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

private const val MODELS_WITH_VENDOR = """catalog_model m LEFT JOIN
    (SELECT id AS vendor_key, name AS vendor_name FROM catalog_vendor WHERE NOT deleted) v ON v.vendor_key=m.vendor_id"""

@Service
internal class CatalogAdminQuery(private val db: JdbcTemplate, transactions: TransactionTemplate) {
    private val snapshot = catalogRead(transactions)

    private fun labelsFor(kind: String) = CatalogLabels(kind == "models" || kind == "vendors" || kind == "providers")

    fun page(kind: String, page: Int?, size: Int?, q: String?, vendorId: String? = null, kimiBatchModelId: String? = null,
             includeReference: Boolean = false): Any {
        if (page == null && size == null && q == null && vendorId == null && kimiBatchModelId == null)
            return snapshot.execute { read(kind, null, includeReference = includeReference) }
        if (vendorId != null && (kind != "publications" || vendorId.isBlank() || vendorId.length > 256) ||
            kimiBatchModelId != null && (kind != "endpoints" || kimiBatchModelId.isBlank() || kimiBatchModelId.length > 256))
            badInput(validationMessage("400.catalog.search"))
        val number = page ?: 1
        val limit = size ?: 50
        if (number < 1 || limit !in 1..200 || (q?.length ?: 0) > 256) badInput(validationMessage("400.catalog.search"))
        return snapshot.execute {
            val (table, key) = tableAndKey(kind)
            val term = q?.trim()?.takeIf { it.isNotEmpty() }
            val values = listOfNotNull(term, vendorId, kimiBatchModelId).toTypedArray()
            val labels = labelsFor(kind)
            val where = catalogSearch(kind, key, term != null, labels) + when {
                vendorId != null -> " AND EXISTS (SELECT FROM catalog_model m WHERE m.id=catalog_publication.model_id AND NOT m.deleted AND m.vendor_id=?)"
                // Draft or disabled endpoints are valid preflight targets. PublicationQuery checks readiness.
                kimiBatchModelId != null -> " AND model_id=? AND provider_id='kimi-official' AND 'openai-batch'=ANY(protocols)"
                else -> ""
            }
            val count = "SELECT count(*) FROM $table WHERE NOT deleted$where"
            val total = if (values.isEmpty()) db.queryForObject(count, Long::class.java)!!
                else db.queryForObject(labels.prefix + count, Long::class.java, *(labels.args + values).toTypedArray())!!
            mapOf("items" to read(kind, null, labels, where, values, limit, (number - 1L) * limit, includeReference), "total" to total,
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

    // Use the caller's write transaction after lockRevision(). Retired IDs also remain reserved.
    fun requireUnused(kind: String, id: String) {
        val (table, key) = tableAndKey(kind)
        if (db.queryForObject("SELECT EXISTS(SELECT FROM $table WHERE $key=?)", Boolean::class.java, catalogId(id)) == true)
            catalogIdTaken()
    }

    // CatalogItemService already holds the revision row. A retired provider must not be restored here.
    fun requireUnconfigured(id: String) {
        val empty = db.query("""SELECT credential_version='' AND api_key_env='' AND
            (NOT jsonb_exists(outbound,'providerAuth') OR
              (outbound->'providerAuth'->>'mode'='azure' AND outbound->'providerAuth'->'azure'->>'identity'=''))
            FROM catalog_provider WHERE id=? AND NOT deleted""",
            { row, _ -> row.getBoolean(1) }, catalogId(id)).singleOrNull() ?: missing()
        if (!empty) conflict(validationMessage("409.catalog.credentialConfigured"))
    }

    // Run under the catalog revision transaction so a later model edit cannot weaken a published fallback.
    fun requirePublishedSpecs(id: String, body: CatalogModel) {
        if (body.contextWindow == null && body.maxOutputTokens == null && body.inputModalities == null &&
            body.outputModalities == null && body.capabilities == null) return
        val reducesLimits = db.queryForObject("""SELECT EXISTS (SELECT FROM catalog_model m
            JOIN catalog_publication_endpoint l ON l.model_id=m.id AND NOT l.deleted
            JOIN catalog_publication p ON p.public_model=l.public_model AND p.allow_mixed_models AND p.active AND NOT p.deleted
            WHERE m.id=? AND (m.context_window>? OR m.max_output_tokens>? OR NOT (m.input_modalities <@ ?::text[])
                OR NOT (m.output_modalities <@ ?::text[]) OR NOT (m.capabilities <@ ?::text[])) AND EXISTS (
                SELECT FROM catalog_publication_endpoint x WHERE x.public_model=p.public_model AND x.model_id<>p.model_id AND NOT x.deleted
            ))""", Boolean::class.java, catalogId(id), body.contextWindow, body.maxOutputTokens, body.inputModalities?.let { names(it, true) },
            body.outputModalities?.let { names(it, true) }, body.capabilities?.let { names(it, true) })
        if (reducesLimits == true) conflict(uiText("catalog.mixedModelEdit"))
    }

    private fun catalogSearch(kind: String, key: String, search: Boolean, labels: CatalogLabels): String {
        if (!search) return ""
        val extra = when (kind) {
            "vendors" -> labels.vendor("id", "name")
            "providers" -> labels.providerName
            "models" -> "${labels.displayName},model_code,vendor_id,${labels.vendor("m.vendor_id", "v.vendor_name")}"
            "endpoints" -> "model_id,provider_id,upstream_model,provider_endpoint_id"
            "publications" -> """model_id,(SELECT string_agg(concat_ws(' ',l.endpoint_id,l.model_id),' ')
                FROM catalog_publication_endpoint l WHERE l.public_model=catalog_publication.public_model AND NOT l.deleted)"""
            else -> "model_id"
        }
        return " AND position(lower(?) in lower(concat_ws(' ',$key,$extra)))>0"
    }

    fun detail(kind: String, id: String, includeReference: Boolean = false): Map<String, Any?> {
        return snapshot.execute {
            val item = read(kind, catalogId(id), includeReference = includeReference).singleOrNull() ?: missing()
            if (kind != "providers" && kind != "publications" && kind != "endpoints") return@execute item
            // The version and any ordered publication links belong to the same repeatable-read snapshot.
            val revision = db.queryForObject("SELECT revision FROM catalog_global_policy WHERE id=1 AND NOT deleted", Long::class.java)
            item + ("catalogRevision" to revision)
        }
    }

    // Never translate writable fields in place: changing the UI language must not change what
    // operators save when they edit a different property of the model or vendor.
    private fun localized(kind: String, labels: CatalogLabels): String {
        if (!labels.english) return ""
        val fields = when (kind) {
            "vendors" -> "'name',${labels.vendor("id", "name")}"
            "providers" -> "'name',${labels.providerName}"
            else -> """'displayName',${labels.displayName},'description',nullif(${labels.description},''),
                'vendorName',${labels.vendor("m.vendor_id", "v.vendor_name")}"""
        }
        return ",jsonb_build_object($fields) AS localized"
    }

    private fun read(kind: String, id: String?, labels: CatalogLabels = labelsFor(kind), where: String = "", search: Array<String> = emptyArray(),
                     size: Int? = null, offset: Long = 0, includeReference: Boolean = false): List<Map<String, Any?>> {
        val key = if (kind == "publications") "public_model" else "id"
        val query = when (kind) {
            "vendors" -> """SELECT id,name,nullif(description,'') AS description,nullif(logo_url,'') AS "logoUrl"
                ${localized(kind, labels)} FROM catalog_vendor"""
            "providers" -> """SELECT id,name,nullif(description,'') AS description,nullif(base_url,'') AS "baseUrl",nullif(api_key_env,'') AS "apiKeyEnv",outbound,
                CASE WHEN outbound->'providerAuth'->>'mode'='none' THEN 'anonymous'
                    WHEN outbound->'providerAuth'->'azure'->>'identity'<>'' THEN 'identity'
                    WHEN credential_version<>'' THEN 'managed' WHEN api_key_env<>'' THEN 'env' ELSE 'none' END AS "credentialMode",
                $CREDENTIAL_METADATA ${localized(kind, labels)} FROM catalog_provider"""
            "models" -> """SELECT m.id, m.vendor_id AS "vendorId", v.vendor_name AS "vendorName", $CARD_COLUMNS
                ${if (includeReference) """,m.metadata->'purchaseReference' AS "purchaseReference" """ else ""}
                ${localized(kind, labels)} FROM $MODELS_WITH_VENDOR"""
            "endpoints" -> """SELECT id,provider_id AS "providerId",model_id AS "modelId",nullif(upstream_model,'') AS "upstreamModel",
                nullif(provider_endpoint_id,'') AS "providerEndpointId",protocols,enabled,nullif(profile,'') AS profile,request_profiles AS "requestProfiles",
                protocol_conversions AS "protocolConversions", approved_protocols AS "approvedProtocols", validation_status AS "validationStatus",
                nullif(validation_error,'') AS "validationError",capability_support AS "capabilitySupport",
                request_stream_usage AS "requestStreamUsage",nullif(api_key_env,'') AS "apiKeyEnv",outbound,
                CASE WHEN credential_version<>'' THEN 'managed' WHEN api_key_env<>'' THEN 'env' ELSE 'inherit' END AS "credentialMode",
                $CREDENTIAL_METADATA,
                batch_timeout_release_concurrency AS "batchTimeoutReleaseConcurrency" FROM catalog_endpoint"""
            "publications" -> """SELECT public_model AS "publicModel",model_id AS "modelId",active,guest_visible AS "guestVisible",
                metadata->'badges' AS badges,metadata->>'lifecycle' AS lifecycle,
                allow_mixed_models AS "allowMixedModels",
                guest_price_mode AS "guestPriceMode",group_ids AS "groupIds",contract_tags AS "contractTags",request_profiles AS "requestProfiles",
                api_endpoints AS "apiEndpoints",open_to_all_teams AS "openToAllTeams" FROM catalog_publication"""
            else -> missing()
        }
        // Dated snapshots and editions can share the entire base model name.
        val exactName = kind == "models" && search.isNotEmpty()
        val order = if (exactName) "(lower(${labels.displayName})=lower(?)) DESC, $key" else key
        val args = labels.args + listOfNotNull<Any>(id) + search.toList() + (if (exactName) search.toList() else emptyList()) +
            if (size == null) emptyList() else listOf(size, offset)
        val rows = db.query(labels.prefix + query + " WHERE NOT deleted" + (if (id == null) "" else " AND $key=?") + where +
            " ORDER BY $order" + if (size == null) "" else " LIMIT ? OFFSET ?",
            { row, _ -> catalogRow(row) }, *args.toTypedArray())
        if (kind != "publications" || rows.isEmpty()) return rows
        val selected = if (id != null || size != null) rows.map { it["publicModel"] } else emptyList()
        val byPublication = if (selected.isEmpty()) "" else "AND l.public_model IN (${selected.joinToString { "?" }}) "
        val links = db.query("""SELECT l.public_model,l.endpoint_id,l.public_quote,l.model_id FROM catalog_publication_endpoint l
            JOIN catalog_endpoint e ON e.id=l.endpoint_id WHERE NOT l.deleted AND NOT e.deleted """ +
            byPublication + "ORDER BY l.public_model,l.route_order,l.endpoint_id", { r, _ ->
            r.getString(1) to PublishedEndpoint(r.getString(2), r.getBoolean(3), r.getString(4))
        }, *selected.toTypedArray()).groupBy({ it.first }, { it.second })
        val selection = if (selected.isEmpty()) "" else " AND g.model IN (${selected.joinToString { "?" }})"
        val counts = db.query("""SELECT g.model,count(*) FROM $EFFECTIVE_TEAM_MODELS g
            JOIN account_team t ON t.id=g.team_id AND t.expires_at>statement_timestamp()
            WHERE NOT g.diagnostic$selection GROUP BY g.model""", { r, _ ->
            r.getString(1) to r.getLong(2)
        }, *selected.toTypedArray()).toMap()
        val support = db.protocolSupport(rows.map { it.getValue("publicModel") as String }.toTypedArray())
        return rows.map { row ->
            val name = row.getValue("publicModel") as String
            row + mapOf("endpoints" to links[name].orEmpty(), "authorizedTeamCount" to (counts[name] ?: 0L),
                "protocolSupport" to support[name].orEmpty())
        }
    }
}
