package org.zooway.control.catalog

import org.zooway.common.i18n.UiLanguage
import java.sql.ResultSet

internal const val CREDENTIAL_METADATA = """nullif(credential_mask,'') AS "credentialMask",
    nullif(credential_version,'') AS "credentialKeyVersion" """

/** One bound dictionary per English query, shared by all facets. Filtering and ranking
 * use exactly the projected fields before pagination. No dictionary is sent in Chinese. */
internal class CatalogLabels(enabled: Boolean = true, published: Boolean = false) {
    val english = enabled && UiLanguage.current() == UiLanguage.EN
    val prefix = if (english) "WITH factory_labels(data) AS MATERIALIZED (VALUES (?::jsonb)) " else ""
    val args = if (english) listOf(FactoryCatalog.englishLabels) else emptyList()

    private fun field(key: String, id: String, column: String) =
        if (english) "coalesce((SELECT data FROM factory_labels)->'$key'->$id->>$column,$column)" else column

    val displayName = field("displayName", "m.id", "m.display_name")
    val description = field("description", "m.id", "m.description")
    fun vendor(id: String, name: String) = field("vendor", id, name)
    val providerName = field("provider", "id", "name")

    private val specs = if (published) "guaranteed" else "m"
    private val display = if (published) "presentation" else "m"
    val cardColumns = """$displayName AS "displayName", m.model_code AS "modelCode", m.category, nullif(m.version,'') AS version, nullif($description,'') AS description,
    m.release_date AS "releaseDate", nullif(m.release_month,'') AS "releaseMonth", nullif($display.lifecycle,'') AS lifecycle, $display.tags, nullif(m.documentation_url,'') AS "documentationUrl", nullif(m.license,'') AS license,
    $specs.context_window AS "contextWindow", $specs.max_output_tokens AS "maxOutputTokens",
    $specs.input_modalities AS "inputModalities", $specs.output_modalities AS "outputModalities", $specs.capabilities"""
}

internal val CARD_COLUMNS = CatalogLabels(enabled = false).cardColumns

internal fun catalogRow(row: ResultSet): Map<String, Any?> = buildMap {
    for (column in 1..row.metaData.columnCount) {
        val name = row.metaData.getColumnLabel(column)
        if (name == "requestStreamUsage") {
            val override = streamUsageOverride(row.getInt(column))
            put("streamUsageMode", when (override) { true -> "ON"; false -> "OFF"; null -> "INHERIT" })
            if (override != null) put(name, override)
            continue
        }
        if (name == "outbound") {
            val transport = row.getString(column)?.let(catalogJson::readTree)
            for (field in listOf("upstreamHeaders", "upstreamHeaderGenerators", "proxy", "usageFormat", "forbiddenRules", "rewrite")) put(field, transport?.get(field))
            transport?.get("providerAuth")?.let { put("providerAuth", it) }
            continue
        }
        val value = row.getObject(column)
        put(name, when {
            name == "purchaseReference" -> purchaseReference(row.getString(column))
            name == "badges" -> row.getString(column)?.let(catalogJson::readTree)
            name == "capabilitySupport" || name == "localized" -> catalogJson.readTree(row.getString(column))
            value is java.sql.Array -> try { (value.array as Array<*>).toList() } finally { value.free() }
            name == "requestProfiles" || name == "protocolConversions" -> catalogProfiles(row.getString(column))
            name == "apiEndpoints" -> catalogRoutes(row.getString(column))
            value is java.sql.Clob -> try { row.getString(column) } finally { value.free() }
            value is java.sql.Date -> value.toLocalDate().toString()
            else -> value
        })
    }
}

internal fun catalogProtocols(value: java.sql.Array): Set<String> = try { (value.array as Array<*>).map { it.toString() }.toSet() } finally { value.free() }
