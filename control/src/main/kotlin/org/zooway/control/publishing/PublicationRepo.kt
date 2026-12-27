package org.zooway.control.publishing

import org.zooway.control.audit.auditChange
import org.zooway.control.catalog.FactoryCatalog
import org.zooway.control.catalog.PublishedEndpoint
import org.zooway.control.catalog.catalogJson
import org.zooway.control.catalog.catalogRoutes
import org.zooway.control.http.missing
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.util.UUID

internal data class SavedPublication(
    val model: String, val active: Boolean, val routes: Map<String, List<String>>,
    val openToAllTeams: Boolean, val groups: Set<String>, val tags: Set<String>, val allowMixedModels: Boolean,
)

@Repository
internal class PublicationRepo(private val db: JdbcTemplate) {
    fun current(key: String): SavedPublication? = db.query(
        """SELECT model_id,active AND NOT deleted,api_endpoints,open_to_all_teams,group_ids,contract_tags,allow_mixed_models
            FROM catalog_publication WHERE public_model=?""", { row, _ ->
            SavedPublication(row.getString(1), row.getBoolean(2), catalogRoutes(row.getString(3)), row.getBoolean(4),
                (row.getArray(5).array as Array<*>).filterIsInstance<String>().toSet(),
                (row.getArray(6).array as Array<*>).filterIsInstance<String>().toSet(), row.getBoolean(7))
        }, key).singleOrNull()

    fun links(key: String): List<PublishedEndpoint> = db.query("""SELECT endpoint_id,public_quote,model_id FROM catalog_publication_endpoint
        WHERE public_model=? AND NOT deleted ORDER BY route_order,endpoint_id""", { row, _ ->
        PublishedEndpoint(row.getString(1), row.getBoolean(2), row.getString(3))
    }, key)

    fun save(key: String, model: String, active: Boolean, fields: Map<String, Any?>, restore: Boolean,
             links: List<PublishedEndpoint>, replaceLinks: Boolean, wasOpen: Boolean, display: Map<String, Any?>) {
        if (replaceLinks) retireRemovedLinks(key, links.map { it.endpointId })
        // model_id and active are always present. The caller holds the catalog revision lock.
        val assignments = fields.keys.map { "$it=?" } + if (restore) listOf("deleted=false") else emptyList()
        val updated = db.update("UPDATE catalog_publication SET last_update_time=clock_timestamp(), ${assignments.joinToString()} WHERE public_model=?",
            *fields.values.toTypedArray(), key)
        if (updated == 0) {
            val columns = listOf("public_model") + fields.keys
            db.update("INSERT INTO catalog_publication(${columns.joinToString()}) VALUES (${columns.joinToString { "?" }})",
                key, *fields.values.toTypedArray())
        }
        if (display.isNotEmpty()) {
            val patch = catalogJson.writeValueAsString(display.filterValues { it != null })
            val changed = db.update("""UPDATE catalog_publication SET last_update_time=clock_timestamp(),
                metadata=(metadata - ?::text[]) || ?::jsonb WHERE public_model=? AND NOT deleted""",
                display.keys.toTypedArray(), patch, key)
            if (changed != 1) missing()
        }
        if (replaceLinks && links.isNotEmpty()) db.batchUpdate("""INSERT INTO catalog_publication_endpoint
            (public_model,endpoint_id,model_id,public_quote,route_order) VALUES (?,?,?,?,?)
            ON CONFLICT (public_model,endpoint_id) DO UPDATE SET deleted=false,public_quote=excluded.public_quote,
            model_id=excluded.model_id,route_order=excluded.route_order,last_update_time=clock_timestamp()""",
            links.mapIndexed { order, link -> arrayOf<Any>(key, link.endpointId, checkNotNull(link.modelId), link.publicQuote == true, order) })
        db.auditChange("catalog.publication_updated", "publication", key, summary = mapOf(
            "active" to active, "modelId" to model, "endpointCount" to links.size,
            "displayFields" to display.keys,
            "allowMixedModels" to fields.getValue("allow_mixed_models"),
            "candidateModels" to links.associate { it.endpointId to it.modelId },
            "previousOpenToAllTeams" to wasOpen, "openToAllTeams" to fields.getValue("open_to_all_teams")))
    }

    private fun retireRemovedLinks(key: String, ids: List<String>) {
        val retired = if (ids.isEmpty()) "" else " AND endpoint_id NOT IN (${ids.joinToString { "?" }})"
        val args = listOf(key) + ids
        db.update("UPDATE catalog_publication_endpoint SET last_update_time=clock_timestamp(), deleted=true WHERE public_model=? AND NOT deleted$retired",
            *args.toTypedArray())
    }

    fun retire(key: String) {
        if (db.update("""UPDATE catalog_publication SET last_update_time=clock_timestamp(), deleted=true
            WHERE public_model=? AND NOT deleted""", key) != 1) missing()
        db.auditChange("catalog.retired", "publications", key)
    }

    fun grant(team: UUID, model: String, endpoint: String) = db.update("""INSERT INTO catalog_prepaid_batch_grant(team_id,public_model,endpoint_id)
        VALUES (?,?,?) ON CONFLICT(team_id,public_model,endpoint_id) DO UPDATE SET last_update_time=clock_timestamp(), deleted=false
        WHERE catalog_prepaid_batch_grant.deleted""", team, model, endpoint) == 1

    fun revoke(team: UUID, model: String, endpoint: String) = db.update("""UPDATE catalog_prepaid_batch_grant SET last_update_time=clock_timestamp(), deleted=true
        WHERE team_id=? AND public_model=? AND endpoint_id=? AND NOT deleted""", team, model, endpoint) == 1

    fun seedFactory(seed: FactoryCatalog) {
        db.batchUpdate("""INSERT INTO catalog_publication(public_model,model_id,active,guest_visible,guest_price_mode,
            group_ids,contract_tags,request_profiles) VALUES (?,?,true,false,'NONE',?,?,?)""", seed.publications)
        db.batchUpdate("""INSERT INTO catalog_publication_endpoint(public_model,endpoint_id,model_id,public_quote,route_order)
            VALUES (?,?,?,false,?)""", seed.links)
    }
}
