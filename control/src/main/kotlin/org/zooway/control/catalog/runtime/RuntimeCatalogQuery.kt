package org.zooway.control.catalog.runtime

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.catalog.RuntimeCatalog.ChatFailover
import org.zooway.common.catalog.RuntimeCatalog.TaskRetryRule
import org.zooway.common.credentials.SealedCredential
import org.zooway.control.catalog.catalogJson
import org.zooway.control.catalog.catalogProfiles
import org.zooway.control.catalog.catalogProtocols
import org.zooway.control.catalog.catalogRead
import org.zooway.control.catalog.catalogRoutes
import org.zooway.control.catalog.streamUsageOverride
import org.zooway.control.catalog.unsupportedCapabilities
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

@Service
internal class RuntimeCatalogQuery(private val db: JdbcTemplate, tx: TransactionTemplate) {
    private val reads = catalogRead(tx)

    fun <T : Any> consistent(block: RuntimeCatalogQuery.() -> T): T = reads.execute { block() }

    fun revision(): Long =
        db.queryForObject("SELECT revision FROM catalog_global_policy WHERE id=1 AND NOT deleted", Long::class.java)!!

    fun snapshot(revision: Long, checks: Map<String, String>): RuntimeCatalog {
        val providers = db.query("SELECT id,nullif(base_url,''),nullif(api_key_env,''),credential_version,credential_ciphertext FROM catalog_provider ORDER BY id") { r, _ ->
            RuntimeCatalog.Provider(r.getString(1), r.getString(2), r.getString(3), envelope(r.getString(4), r.getString(5)))
        }
        // Private snapshots retain retired transports for polling jobs accepted before retirement.
        val endpoints = db.query("""SELECT e.id,e.provider_id,e.model_id,coalesce(nullif(e.upstream_model,''),m.model_code),nullif(e.provider_endpoint_id,''),
            e.protocols,nullif(e.profile,''),e.request_profiles,e.request_stream_usage,nullif(e.api_key_env,''),
            (e.enabled AND NOT e.deleted AND NOT m.deleted AND NOT v.deleted AND NOT s.deleted),e.retired_protocols,e.enabled,
            e.validation_status,nullif(e.validation_error,''),e.approved_protocols,e.protocol_conversions,nullif(m.max_output_tokens,-1),e.capability_support,e.probe_capabilities,
            e.credential_version,e.credential_ciphertext
            FROM catalog_endpoint e JOIN catalog_model m ON m.id=e.model_id JOIN catalog_vendor v ON v.id=m.vendor_id
            JOIN catalog_provider s ON s.id=e.provider_id ORDER BY e.id""") { r, _ ->
            val protocols = catalogProtocols(r.getArray(6))
            val approved = catalogProtocols(r.getArray(16))
            RuntimeCatalog.Endpoint(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), protocols,
                r.getString(7), catalogProfiles(r.getString(8)), streamUsageOverride(r.getInt(9)), r.getString(10), r.getBoolean(11),
                catalogProtocols(r.getArray(12)) + if (r.getBoolean(13)) approved.intersect(protocols) else emptySet(), approved,
                r.getString(14), r.getString(15), catalogProfiles(r.getString(17)), r.getObject(18, Long::class.javaObjectType),
                unsupportedCapabilities(r.getString(19), r.getString(20)), envelope(r.getString(21), r.getString(22)))
        }
        val links = db.query("""SELECT l.public_model,l.endpoint_id,l.model_id,m.context_window,m.max_output_tokens
            FROM catalog_publication_endpoint l JOIN catalog_model m ON m.id=l.model_id
            WHERE NOT l.deleted ORDER BY l.public_model,l.route_order,l.endpoint_id""") { r, _ ->
            r.getString(1) to Link(r.getString(2), r.getString(3), r.getLong(4), r.getLong(5)) }
            .groupBy({ it.first }, { it.second })
        val enabled = endpoints.filter { it.enabled() && it.approvedProtocols().isNotEmpty() }.associateBy { it.id() }
        val publications = db.query("""SELECT p.public_model,p.model_id,p.request_profiles,p.api_endpoints,p.allow_mixed_models
            FROM catalog_publication p JOIN catalog_model m ON m.id=p.model_id AND NOT m.deleted
            JOIN catalog_vendor v ON v.id=m.vendor_id AND NOT v.deleted
            WHERE p.active AND NOT p.deleted ORDER BY p.public_model""") { r, _ ->
            val name = r.getString(1)
            publication(name, r.getString(2), catalogProfiles(r.getString(3)), catalogRoutes(r.getString(4)),
                r.getBoolean(5), links[name].orEmpty(), enabled)
        }.filter { it.endpointIds().isNotEmpty() || it.apiEndpoints().isNotEmpty() }
        return RuntimeCatalog(revision, providers, endpoints, publications, taskRetryRules(), chatFailover(),
            outbound(), systemPromptPrefixes(), checks)
    }

    private data class Link(val id: String, val model: String, val context: Long, val output: Long)

    private fun publication(name: String, model: String, profiles: Map<String, String>, configured: Map<String, List<String>>,
                            allowMixed: Boolean, links: List<Link>, enabled: Map<String, RuntimeCatalog.Endpoint>): RuntimeCatalog.Publication {
        val byId = links.associateBy { it.id }
        val mixed = mutableMapOf<String, RuntimeCatalog.MixedRoute>()
        val routes = configured.mapValues { (api, ids) ->
            val ordered = ids.mapNotNull(byId::get)
            val approved = ordered.filter { api in enabled[it.id]?.approvedProtocols().orEmpty() }
            if (ordered.none { it.model != model }) return@mapValues approved.map { it.id }
            // Keep these limits stable across transient outages. Reapproval as a conversion does not restore native consent.
            if (allowMixed && ordered.any { it.model == model } && ordered.all { it.context > 0 && it.output > 0 }) {
                val native = approved.filter { api in enabled.getValue(it.id).protocols() }.map { it.id }
                mixed[api] = RuntimeCatalog.MixedRoute(native, ordered.minOf { it.context }, ordered.minOf { it.output })
            }
            emptyList()
        }
        val eligible = if (routes.isEmpty()) links.filter { it.model == model && it.id in enabled }.map { it.id }
            else (routes.values.flatten() + mixed.values.flatMap { it.endpointIds() })
        val selected = eligible.toSet()
        return RuntimeCatalog.Publication(name, model, links.map { it.id }.filter(selected::contains), profiles, routes, mixed)
    }

    fun taskRetryRules(): List<TaskRetryRule> {
        val json = db.queryForObject("SELECT task_retry_rules FROM catalog_global_policy WHERE id=1 AND NOT deleted", String::class.java)!!
        return catalogJson.readValue(json, Array<TaskRetryRule>::class.java).asList()
    }

    fun chatFailover(): ChatFailover {
        val json = db.queryForObject("SELECT chat_failover FROM catalog_global_policy WHERE id=1 AND NOT deleted", String::class.java)!!
        return catalogJson.readValue(json, ChatFailover::class.java)
    }

    fun isolation(): RuntimeCatalog.Isolation = catalogJson.readValue(
        db.queryForObject("SELECT outbound_security FROM catalog_global_policy WHERE id=1 AND NOT deleted", String::class.java)!!,
        RuntimeCatalog.Isolation::class.java)

    private fun outbound(): RuntimeCatalog.Outbound {
        // Retired transports still poll tasks that were accepted while the endpoint was published.
        fun <T> values(sql: String, type: Class<T>): Map<String, T> =
            db.query(sql) { row, _ -> row.getString(1) to catalogJson.readValue(row.getString(2), type) }.toMap()
        return RuntimeCatalog.Outbound(
            values("SELECT id,outbound FROM catalog_provider WHERE outbound<>'{}'", RuntimeCatalog.Transport::class.java),
            values("SELECT id,outbound FROM catalog_endpoint WHERE outbound<>'{}'", RuntimeCatalog.Transport::class.java),
            values("SELECT id,compat_transform FROM catalog_endpoint WHERE compat_transform<>'{}'", RuntimeCatalog.Compat::class.java),
            isolation())
    }

    fun systemPromptPrefixes(): List<RuntimeCatalog.SystemPromptPrefix> =
        db.query("""SELECT s.scope,s.target,s.prefix,s.version FROM catalog_global_policy p
            CROSS JOIN jsonb_to_recordset(p.system_prompt_prefixes) AS s(scope text,target text,prefix text,version uuid,deleted boolean)
            WHERE p.id=1 AND NOT p.deleted AND NOT s.deleted ORDER BY s.scope,s.target""") { row, _ ->
            RuntimeCatalog.SystemPromptPrefix(row.getString(1), row.getString(2), row.getString(3), row.getObject(4, UUID::class.java))
        }

    /** Runs on the catalog edit's connection so the scope is checked in the same transaction as its prefix. */
    fun prefixTargetExists(scope: String, id: Any): Boolean {
        val sql = when (scope) {
            "team" -> "SELECT EXISTS(SELECT FROM account_team WHERE id=? AND NOT deleted)"
            "user" -> "SELECT EXISTS(SELECT FROM account_user WHERE id=? AND NOT deleted)"
            "public_model" -> "SELECT EXISTS(SELECT FROM catalog_publication WHERE public_model=? AND NOT deleted)"
            "endpoint" -> "SELECT EXISTS(SELECT FROM catalog_endpoint WHERE id=? AND NOT deleted)"
            else -> error("Unexpected prefix scope")
        }
        return db.queryForObject(sql, Boolean::class.java, id) == true
    }
}

private fun envelope(version: String, ciphertext: String) =
    if (version.isEmpty()) null else SealedCredential(version, ciphertext)
