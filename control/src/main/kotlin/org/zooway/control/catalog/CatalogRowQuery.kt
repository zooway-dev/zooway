package org.zooway.control.catalog

import java.sql.ResultSet

internal const val CREDENTIAL_METADATA = """nullif(credential_mask,'') AS "credentialMask",
    nullif(credential_version,'') AS "credentialKeyVersion" """

internal const val CARD_COLUMNS = """m.display_name AS "displayName", m.model_code AS "modelCode", m.category, nullif(m.version,'') AS version, nullif(m.description,'') AS description,
    m.release_date AS "releaseDate", nullif(m.release_month,'') AS "releaseMonth", nullif(m.lifecycle,'') AS lifecycle, m.tags, nullif(m.documentation_url,'') AS "documentationUrl", nullif(m.license,'') AS license,
    m.context_window AS "contextWindow", m.max_output_tokens AS "maxOutputTokens",
    m.input_modalities AS "inputModalities", m.output_modalities AS "outputModalities", m.capabilities"""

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
            for (field in listOf("upstreamHeaders", "upstreamHeaderGenerators", "proxy", "usageFormat", "forbiddenRules")) put(field, transport?.get(field))
            continue
        }
        val value = row.getObject(column)
        put(name, when {
            name == "capabilitySupport" -> catalogJson.readTree(row.getString(column))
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
