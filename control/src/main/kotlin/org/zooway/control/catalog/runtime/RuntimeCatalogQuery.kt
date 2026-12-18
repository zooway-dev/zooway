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
        val links = db.query("""SELECT public_model,endpoint_id FROM catalog_publication_endpoint
            WHERE NOT deleted ORDER BY public_model,route_order, endpoint_id""") { r, _ -> r.getString(1) to r.getString(2) }
            .groupBy({ it.first }, { it.second })
        val capabilities = endpoints.filter { it.enabled() && it.approvedProtocols().isNotEmpty() }.associate { it.id() to it.approvedProtocols() }
        val publications = db.query("SELECT public_model,model_id,request_profiles,api_endpoints FROM catalog_publication WHERE active AND NOT deleted ORDER BY public_model") { r, _ ->
            val name = r.getString(1)
            val linked = links[name].orEmpty().filter(capabilities::containsKey)
            val routes = catalogRoutes(r.getString(4)).mapValues { (api, ids) -> ids.filter { it in linked && api in capabilities[it].orEmpty() } }
            val effective = if (routes.isEmpty()) linked else linked.filter(routes.values.flatten().toSet()::contains)
            RuntimeCatalog.Publication(name, r.getString(2), effective, catalogProfiles(r.getString(3)), routes)
        }.filter { it.endpointIds().isNotEmpty() || it.apiEndpoints().isNotEmpty() }
        return RuntimeCatalog(revision, providers, endpoints, publications, taskRetryRules(), chatFailover(),
            outbound(), systemPromptPrefixes(), checks)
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
