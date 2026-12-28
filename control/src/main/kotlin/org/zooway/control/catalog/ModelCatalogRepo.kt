package org.zooway.control.catalog

import org.zooway.control.http.validationMessage
import org.zooway.common.catalog.AzureBinding
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.id.UuidV7
import org.zooway.control.audit.auditChange
import org.zooway.control.config.CREDENTIAL_KEY_CHECKS
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import java.sql.Statement
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.node.ObjectNode

/** Resolve the model bound to this endpoint, independently of its public name. */
internal fun JdbcTemplate.endpointContextWindow(endpointId: String): Long? =
    query("""SELECT m.context_window FROM catalog_endpoint e JOIN catalog_model m ON m.id=e.model_id
        WHERE e.id=? AND NOT e.deleted AND NOT m.deleted""", { row, _ -> row.getLong(1) }, endpointId).singleOrNull()

/** Uses the enclosing catalog transaction. Retired transports may still be used by previously accepted jobs. */
@Repository
internal class ModelCatalogRepo(private val db: JdbcTemplate) {
    fun lockPoolEndpoints(key: String, ids: Array<String>): Map<String, String> {
        // Lock old and requested endpoints in one order. Competing pool edits cannot both claim the same endpoint.
        val bound = mutableMapOf<String,String>()
        db.query("""SELECT id,provider_concurrency_key,deleted FROM catalog_endpoint
            WHERE (provider_concurrency_key<>'' AND provider_concurrency_key=?) OR id=ANY(?::text[]) ORDER BY id FOR UPDATE""",
            RowCallbackHandler { r -> if (!r.getBoolean(3)) bound[r.getString(1)] = r.getString(2) }, key, ids)
        return bound
    }

    fun replacePoolEndpoints(key: String, ids: Array<String>) {
        db.update("""UPDATE catalog_endpoint SET provider_concurrency_key='',last_update_time=clock_timestamp()
            WHERE provider_concurrency_key<>'' AND provider_concurrency_key=? AND NOT(id=ANY(?::text[]))""", key, ids)
        db.update("""UPDATE catalog_endpoint SET provider_concurrency_key=?,last_update_time=clock_timestamp()
            WHERE id=ANY(?::text[]) AND provider_concurrency_key='' AND NOT deleted""", key, ids)
    }

    fun clearPoolEndpoints(key: String) {
        db.update("""WITH bound AS (SELECT id FROM catalog_endpoint WHERE provider_concurrency_key<>'' AND provider_concurrency_key=? ORDER BY id FOR UPDATE)
            UPDATE catalog_endpoint e SET provider_concurrency_key='',last_update_time=clock_timestamp() FROM bound WHERE e.id=bound.id""", key)
    }

    fun requiredKeyChecks(): Map<String, String> = db.query("""SELECT u.version, coalesce(k.key_check,'')
        FROM (SELECT credential_version AS version FROM catalog_provider WHERE credential_version<>''
              UNION SELECT credential_version FROM catalog_endpoint WHERE credential_version<>'') u
        LEFT JOIN $CREDENTIAL_KEY_CHECKS k ON k.version=u.version""") { row, _ ->
        row.getString(1) to row.getString(2)
    }.toMap()

    fun currentMask(kind: String, id: String): Pair<String, String>? {
        val sql = when (kind) {
            "provider" -> "SELECT credential_mask,credential_fingerprint FROM catalog_provider WHERE id=? AND credential_version<>''"
            "endpoint" -> "SELECT credential_mask,credential_fingerprint FROM catalog_endpoint WHERE id=? AND credential_version<>''"
            else -> error("Unsupported catalog credential owner")
        }
        return db.query(sql, { row, _ -> row.getString(1) to row.getString(2) }, id).singleOrNull()
    }

    fun lockRevision(): Long = db.queryForObject(
        "SELECT revision FROM catalog_global_policy WHERE id=1 AND NOT deleted FOR UPDATE", Long::class.java)!!

    fun advanceRevision() {
        db.update("UPDATE catalog_global_policy SET last_update_time=clock_timestamp(), revision=revision+1 WHERE id=1 AND NOT deleted")
    }

    fun audit(action: String, type: String, id: Any, summary: Map<String, Any?> = emptyMap()) =
        db.auditChange(action, type, id, summary = summary)

    fun retire(kind: String, key: String): Boolean {
        val sql = when (kind) {
            "vendors" -> "UPDATE catalog_vendor SET last_update_time=clock_timestamp(), deleted=true WHERE id=? AND NOT deleted"
            "providers" -> "UPDATE catalog_provider SET last_update_time=clock_timestamp(), deleted=true WHERE id=? AND NOT deleted"
            "models" -> "UPDATE catalog_model SET last_update_time=clock_timestamp(), deleted=true WHERE id=? AND NOT deleted"
            "endpoints" -> "UPDATE catalog_endpoint SET last_update_time=clock_timestamp(), deleted=true WHERE id=? AND NOT deleted"
            else -> missing()
        }
        return db.update(sql, key) == 1
    }

    fun saveVendor(key: String, fields: Map<String, Any?>, restore: Boolean = true,
                   createDefaults: Map<String, Any?> = emptyMap(), required: Map<String, String> = emptyMap()) =
        save(key, fields, restore, createDefaults, required, "SELECT count(*) FROM catalog_vendor WHERE id=?",
            "UPDATE catalog_vendor SET last_update_time=clock_timestamp()", "INSERT INTO catalog_vendor")

    fun saveProvider(key: String, fields: Map<String, Any?>, restore: Boolean = true,
                   createDefaults: Map<String, Any?> = emptyMap(), required: Map<String, String> = emptyMap()) =
        save(key, fields, restore, createDefaults, required, "SELECT count(*) FROM catalog_provider WHERE id=?",
            "UPDATE catalog_provider SET last_update_time=clock_timestamp()", "INSERT INTO catalog_provider")

    fun saveModel(key: String, fields: Map<String, Any?>, restore: Boolean = true,
                   createDefaults: Map<String, Any?> = emptyMap(), required: Map<String, String> = emptyMap()) =
        save(key, fields, restore, createDefaults, required, "SELECT count(*) FROM catalog_model WHERE id=?",
            "UPDATE catalog_model SET last_update_time=clock_timestamp()", "INSERT INTO catalog_model")

    // The catalog revision transaction also covers creates and partial edits to the same model.
    fun mergePurchaseReference(key: String, patch: Map<String, String>) {
        val updated = db.update("""WITH changed AS (
                SELECT id,jsonb_build_object('currency','CNY') || coalesce(metadata->'purchaseReference','{}'::jsonb)
                    || ?::jsonb AS price FROM catalog_model WHERE id=? AND NOT deleted
            ) UPDATE catalog_model m SET last_update_time=clock_timestamp(), metadata=CASE
                WHEN coalesce(price->>'cacheMiss','')='' AND coalesce(price->>'cacheHit','')='' AND coalesce(price->>'output','')=''
                THEN m.metadata-'purchaseReference' ELSE jsonb_set(m.metadata,'{purchaseReference}',price) END
            FROM changed WHERE m.id=changed.id""", catalogJson.writeValueAsString(patch), key)
        if (updated != 1) missing()
    }

    fun saveEndpoint(key: String, fields: Map<String, Any?>, restore: Boolean = true,
                   createDefaults: Map<String, Any?> = emptyMap(), required: Map<String, String> = emptyMap()) =
        save(key, fields, restore, createDefaults, required, "SELECT count(*) FROM catalog_endpoint WHERE id=?",
            "UPDATE catalog_endpoint SET last_update_time=clock_timestamp()", "INSERT INTO catalog_endpoint")

    /** Fields and SQL prefixes come from the four typed edits above, under the catalog revision lock. */
    private fun save(key: String, fields: Map<String, Any?>, restore: Boolean, createDefaults: Map<String, Any?>,
                     required: Map<String, String>, existsSql: String, updateSql: String, insertSql: String) {
        val assignments = fields.keys.map { "$it=?" } + if (restore) listOf("deleted=false") else emptyList()
        val exists = if (assignments.isEmpty()) {
            db.queryForObject(existsSql, Int::class.java, key) == 1
        } else {
            db.update("$updateSql, ${assignments.joinToString()} WHERE id=?", *fields.values.toTypedArray(), key) == 1
        }
        if (exists) return
        val values = createDefaults + fields
        for ((column, name) in required) if (values[column] == null) badInput(validationMessage("field.required", name))
        val columns = listOf("id") + values.keys
        db.update("$insertSql(${columns.joinToString()}) VALUES (${columns.joinToString { "?" }})", key, *values.values.toTypedArray())
    }

    fun savedEndpoint(id: String): SavedEndpoint? = db.query("""SELECT provider_id,model_id,protocols,enabled,
        nullif(upstream_model,''),nullif(provider_endpoint_id,''),nullif(profile,''),request_profiles,request_stream_usage,nullif(api_key_env,''),deleted,retired_protocols,approved_protocols,protocol_conversions,capability_support
        FROM catalog_endpoint WHERE id=?""", { r, _ ->
        val config = EndpointConfig(r.getString(1), r.getString(2), catalogProtocols(r.getArray(3)), r.getBoolean(4),
            r.getString(5), r.getString(6), r.getString(7), catalogProfiles(r.getString(8)), streamUsageOverride(r.getInt(9)), r.getString(10),
            catalogProfiles(r.getString(14)), capabilitySupport(r.getString(15)))
        SavedEndpoint(config, r.getBoolean(11), catalogProtocols(r.getArray(12)), catalogProtocols(r.getArray(13)))
    }, id).singleOrNull()

    fun providerAddress(key: String): Pair<String, AzureBinding?>? = db.query(
        """SELECT base_url,outbound->'providerAuth'->'azure' FROM catalog_provider WHERE id=?""",
        { r, _ -> r.getString(1) to r.getString(2)?.let { catalogJson.readValue(it, AzureBinding::class.java) } }, key).singleOrNull()

    fun hasEndpointCredential(provider: String) = db.queryForObject("""SELECT EXISTS (
        SELECT FROM catalog_endpoint WHERE provider_id=? AND (credential_version<>'' OR api_key_env<>''))""",
        Boolean::class.java, provider) == true

    // A changed resource, API shape or principal cannot borrow a previous deployment's approval.
    private fun recheck(azure: Boolean) = if (!azure) RECHECK_TRANSPORT else
        "approved_protocols='{}',validation_status='pending',validation_error='',probe_capabilities='{}',latest_probe='{}'"

    fun recheckProviderEndpoints(key: String, origin: String?, credential: String?, changedKey: Boolean, azure: Boolean) {
        db.update("""UPDATE catalog_endpoint SET last_update_time=clock_timestamp(), ${recheck(azure)} WHERE provider_id=? AND NOT deleted AND EXISTS
            (SELECT 1 FROM catalog_provider WHERE id=? AND (base_url<>coalesce(?,base_url) OR api_key_env<>coalesce(?,api_key_env)
                OR (? AND catalog_endpoint.api_key_env='' AND catalog_endpoint.credential_version='')))""",
            key, key, origin, credential, changedKey)
    }

    fun batchTimeoutRelease(key: String, release: Boolean) {
        db.update("""UPDATE catalog_endpoint SET batch_timeout_release_concurrency=?,last_update_time=clock_timestamp()
            WHERE id=? AND batch_timeout_release_concurrency<>?""", release, key, release)
    }

    fun updateCapabilities(key: String, support: Map<String, Map<String, Boolean>>) {
        db.update("UPDATE catalog_endpoint SET last_update_time=clock_timestamp(), capability_support=?::jsonb WHERE id=?", catalogJson.writeValueAsString(support), key)
    }

    fun resetProbedCapabilities(key: String, support: Map<String, Map<String, Boolean>>) {
        db.update("UPDATE catalog_endpoint SET last_update_time=clock_timestamp(), capability_support=?::jsonb,probe_capabilities='{}',latest_probe='{}' WHERE id=?",
            catalogJson.writeValueAsString(support), key)
    }

    fun applyEndpointChecks(checks: List<RuntimeCatalog.EndpointCheck>): Boolean {
        val desired = db.query("""SELECT id,protocols,protocol_conversions FROM catalog_endpoint
            WHERE validation_status<>'passed' AND NOT deleted""") { r, _ ->
            r.getString(1) to inboundProtocols(catalogProtocols(r.getArray(2)), catalogProfiles(r.getString(3))).toTypedArray()
        }.toMap()
        // Different Protocol instances may reject the same configuration for different reasons.
        // Keep its first failure until a successful validation or an edit resets the status.
        val results = db.batchUpdate("""UPDATE catalog_endpoint SET last_update_time=clock_timestamp(), approved_protocols=CASE
            WHEN ? THEN ? WHEN validation_status='rechecking' THEN ? ELSE approved_protocols END,validation_status=?,validation_error=?
            WHERE id=? AND NOT deleted AND validation_status<>'passed' AND validation_status<>?""",
            checks.map { check ->
                val error = check.error()?.take(512)
                val status = if (error == null) "passed" else "failed"
                arrayOf<Any?>(error == null, desired[check.endpointId()] ?: emptyArray<String>(), emptyArray<String>(), status, error.orEmpty(), check.endpointId(), status)
            })
        return results.any { it > 0 || it == Statement.SUCCESS_NO_INFO }
    }

    fun writeIsolation(policy: RuntimeCatalog.Isolation) {
        db.update("UPDATE catalog_global_policy SET last_update_time=clock_timestamp(), outbound_security=?::jsonb WHERE id=1",
            catalogJson.writeValueAsString(policy))
        checkProviderAuth()
    }

    fun writeProviderAuth(id: String, auth: RuntimeCatalog.ProviderAuth) {
        val patch = if (auth.mode() == "default") "{}" else catalogJson.writeValueAsString(mapOf("providerAuth" to auth))
        val changed = db.update("""UPDATE catalog_provider SET last_update_time=clock_timestamp(),
            outbound=(outbound-'providerAuth') || ?::jsonb WHERE id=? AND NOT deleted
            AND outbound IS DISTINCT FROM ((outbound-'providerAuth') || ?::jsonb)""", patch, id, patch)
        if (changed != 0) db.update("""UPDATE catalog_endpoint SET last_update_time=clock_timestamp(),
            ${recheck(auth.azure() != null)} WHERE provider_id=? AND NOT deleted""", id)
    }

    // Validate the resulting configuration in the catalog write transaction, in either edit order.
    fun checkProviderAuth(provider: String? = null, endpoint: String? = null) {
        val scope = when {
            provider != null -> "AND p.id=?"
            endpoint != null -> "AND e.id=?"
            else -> ""
        }
        val conflict = db.queryForObject("""SELECT EXISTS (
            SELECT FROM catalog_provider p LEFT JOIN catalog_endpoint e ON e.provider_id=p.id AND NOT e.deleted
            CROSS JOIN catalog_global_policy g
            CROSS JOIN LATERAL (SELECT p.outbound->'providerAuth'->>'mode' AS mode,
                CASE WHEN p.outbound->'providerAuth'->>'mode'='azure' THEN 'api-key'
                    ELSE lower(p.outbound->'providerAuth'->>'header') END AS header,
                p.outbound->'providerAuth'->'azure' AS azure) auth
            WHERE g.id=1 AND NOT p.deleted AND jsonb_exists(p.outbound,'providerAuth') $scope AND (
                p.base_url='' OR EXISTS (SELECT FROM unnest(e.protocols) api WHERE NOT starts_with(api,'openai-'))
                OR ((auth.mode='none' OR auth.azure->>'identity'<>'') AND
                    (p.credential_version<>'' OR p.api_key_env<>'' OR e.credential_version<>'' OR e.api_key_env<>''))
                OR (auth.mode='azure' AND auth.azure->>'version'<>'v1' AND 'openai-responses'=ANY(e.protocols))
                OR (auth.mode='header' AND p.credential_version='' AND p.api_key_env='')
                OR (auth.mode IN ('header','azure') AND EXISTS (
                    SELECT FROM (SELECT jsonb_object_keys(p.outbound->'upstreamHeaders') AS name
                        UNION ALL SELECT jsonb_object_keys(p.outbound->'upstreamHeaderGenerators')
                        UNION ALL SELECT jsonb_object_keys(e.outbound->'upstreamHeaders')
                        UNION ALL SELECT jsonb_object_keys(e.outbound->'upstreamHeaderGenerators')
                        UNION ALL SELECT jsonb_array_elements_text(g.outbound_security->'extraBlockedUpstreamHeaders')
                    ) headers WHERE lower(name)=auth.header))
            ))""", Boolean::class.java, *listOfNotNull(provider, endpoint).toTypedArray())
        if (conflict == true) badInput(validationMessage("400.catalog.providerAuthConflict"))
        db.checkRewriteBindings(scope, listOfNotNull(provider, endpoint))
    }

    fun checkKeyHeaderBindings() = db.checkRewriteBindings("", emptyList())

    fun writeTransport(provider: Boolean, id: String, transport: RuntimeCatalog.Transport) {
        // Each editor owns only the groups it sends. In particular neither editor owns providerAuth.
        val changes = transportPatch(transport)
        val update = if (provider) "UPDATE catalog_provider" else "UPDATE catalog_endpoint"
        val sql = """$update SET last_update_time=clock_timestamp(),
            outbound=(outbound - ?::text[]) || ?::jsonb WHERE id=? AND NOT deleted RETURNING outbound"""
        val saved = db.query(sql, { row, _ -> catalogJson.readValue(row.getString(1), RuntimeCatalog.Transport::class.java) },
            changes.keys.toTypedArray(), catalogJson.writeValueAsString(changes.filterValues { it != null }), id).singleOrNull() ?: missing()
        val names = saved.upstreamHeaders().orEmpty().keys.toList() + saved.upstreamHeaderGenerators().orEmpty().keys
        if (names.size > 64 || names.map(String::lowercase).distinct().size != names.size) badInput("Duplicate or too many headers")
        if (provider) checkProviderAuth(provider = id) else checkProviderAuth(endpoint = id)
        val binding = if (provider) "provider_id" else "id"
        db.update("UPDATE catalog_endpoint SET last_update_time=clock_timestamp(), $RECHECK_TRANSPORT WHERE $binding=? AND NOT deleted", id)
    }

    fun writeCompat(id: String, compat: RuntimeCatalog.Compat) {
        if (db.update("UPDATE catalog_endpoint SET last_update_time=clock_timestamp(), compat_transform=?::jsonb WHERE id=? AND NOT deleted",
                catalogJson.writeValueAsString(compat), id) == 0) missing()
    }

    fun retryProviderIds(): Set<String> =
        db.queryForList("SELECT id FROM catalog_provider WHERE NOT deleted", String::class.java).filterNotNull().toSet()

    fun retryEndpointIds(): List<String?> =
        db.queryForList("SELECT id FROM catalog_endpoint WHERE NOT deleted", String::class.java)

    fun writeRetryRules(rules: List<RuntimeCatalog.TaskRetryRule>) {
        db.update("UPDATE catalog_global_policy SET last_update_time=clock_timestamp(), task_retry_rules=?::jsonb WHERE id=1 AND NOT deleted",
            catalogJson.writeValueAsString(rules))
    }

    fun writeChatFailover(policy: RuntimeCatalog.ChatFailover) {
        db.update("UPDATE catalog_global_policy SET last_update_time=clock_timestamp(), chat_failover=?::jsonb WHERE id=1 AND NOT deleted",
            catalogJson.writeValueAsString(policy))
    }

    // CatalogRevisionManager holds this row across the edit and revision change. Match retired entries
    // too, so restoring a prefix reuses its original slot. The array length is the insertion index.
    private val prefixSlot = """SELECT item, ARRAY[coalesce(pos-1,jsonb_array_length(p.system_prompt_prefixes))::text] AS path
        FROM catalog_global_policy p
        LEFT JOIN LATERAL jsonb_array_elements(p.system_prompt_prefixes) WITH ORDINALITY AS slots(item,pos)
            ON item->>'scope'=? AND item->>'target'=?
        WHERE p.id=1 AND NOT p.deleted"""

    fun removePromptPrefix(scope: String, target: String): Boolean =
        db.update("""UPDATE catalog_global_policy SET last_update_time=clock_timestamp(),
            system_prompt_prefixes=jsonb_set(system_prompt_prefixes,s.path,
                s.item || jsonb_build_object('deleted',true,'lastUpdateTime',clock_timestamp()))
            FROM ($prefixSlot) s WHERE id=1 AND NOT deleted AND NOT (s.item->>'deleted')::boolean""", scope, target) > 0

    fun hasPromptPrefix(scope: String, target: String): Boolean =
        db.queryForObject("SELECT EXISTS(SELECT FROM ($prefixSlot) s WHERE NOT (s.item->>'deleted')::boolean)",
            Boolean::class.java, scope, target) == true

    fun writePromptPrefix(scope: String, target: String, prefix: String): Boolean =
        db.update("""UPDATE catalog_global_policy SET last_update_time=clock_timestamp(),
            system_prompt_prefixes=jsonb_set(system_prompt_prefixes,s.path,
                jsonb_build_object('scope',?::text,'target',?::text,'prefix',?::text,'version',?::uuid,
                    'createTime',coalesce(s.item->'createTime',to_jsonb(statement_timestamp())),
                    'lastUpdateTime',CASE WHEN s.item IS NULL THEN statement_timestamp() ELSE clock_timestamp() END,
                    'deleted',false))
            FROM ($prefixSlot) s WHERE id=1 AND NOT deleted
            AND (s.item IS NULL OR (s.item->>'deleted')::boolean OR s.item->>'prefix'<>?)""",
            scope, target, prefix, UuidV7.create(), scope, target, prefix) > 0

    @Transactional
    fun authorizeDiscovery(id: String): Long {
        // The single statement certifies both the revision and the live provider. Retired providers remain
        // in runtime snapshots for old jobs and must not be contacted for a new discovery.
        val revision = db.query("""SELECT revision FROM catalog_global_policy
            WHERE id=1 AND NOT deleted AND EXISTS (SELECT FROM catalog_provider WHERE id=? AND NOT deleted)""",
            { row, _ -> row.getLong(1) }, id).singleOrNull() ?: missing()
        audit("diagnostics.discover_models_authorized", "provider", id)
        return revision
    }

    @Transactional
    fun authorizeTrialSync(id: String): Long {
        // Validation can complete between the browser read and this request. Only the later
        // model authorization requires an exact match against the reviewed, approved revision.
        val revision = db.query("""SELECT revision FROM catalog_global_policy WHERE id=1 AND NOT deleted
            AND EXISTS (SELECT FROM catalog_endpoint WHERE id=? AND enabled AND NOT deleted)""",
            { row, _ -> row.getLong(1) }, id).singleOrNull() ?: missing()
        audit("diagnostics.trial_sync_authorized", "endpoint", id)
        return revision
    }

    fun probeCapabilities(id: String, api: String): Pair<ObjectNode, Boolean>? =
        db.query("SELECT probe_capabilities::text,?=ANY(protocols) FROM catalog_endpoint WHERE id=? AND NOT deleted",
            { row, _ -> (catalogJson.readTree(row.getString(1)) as ObjectNode) to row.getBoolean(2) }, api, id).singleOrNull()

    fun writeProbe(id: String, capabilities: ObjectNode, at: Instant, body: ObjectNode) {
        db.update("""UPDATE catalog_endpoint SET last_update_time=clock_timestamp(), probe_capabilities=?::jsonb,
            latest_probe=CASE WHEN latest_probe='{}'::jsonb OR (latest_probe->>'probedAt')::timestamptz <= ?::timestamptz
            THEN ?::jsonb ELSE latest_probe END WHERE id=?""", catalogJson.writeValueAsString(capabilities),
            at.toString(), catalogJson.writeValueAsString(body), id)
    }

    fun lastProbe(id: String): Pair<String, String>? =
        db.query("SELECT latest_probe::text,compat_transform::text FROM catalog_endpoint WHERE id=? AND NOT deleted",
            { row, _ -> row.getString(1) to row.getString(2) }, id).singleOrNull()

    fun seedFactory(seed: FactoryCatalog) {
        db.batchUpdate("INSERT INTO catalog_provider(id,name) VALUES (?,?)", seed.providers)
        db.batchUpdate("INSERT INTO catalog_vendor(id,name) VALUES (?,?)", seed.vendors)
        db.batchUpdate("""INSERT INTO catalog_model(id,vendor_id,model_code,display_name,category,release_date,release_month,
            tags,input_modalities,output_modalities,capabilities,description,documentation_url,context_window,max_output_tokens)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", seed.models)
        db.batchUpdate("""INSERT INTO catalog_endpoint(id,provider_id,model_id,upstream_model,protocols,enabled,
            profile,request_profiles,request_stream_usage,compat_transform) VALUES (?,?,?,?,?,true,?,?,?,?::jsonb)""", seed.endpoints)
    }

    fun setPrepaidMediaLimits(endpoint: String, api: String, limitsJson: String): Int =
        db.update("""UPDATE catalog_endpoint e SET last_update_time=clock_timestamp(),
            prepaid_media_limits=jsonb_set(e.prepaid_media_limits,ARRAY[?::text],
                ?::jsonb || jsonb_build_object('target',jsonb_build_object('providerId',e.provider_id,
                'providerModel',coalesce(nullif(e.upstream_model,''),m.model_code),
                'outboundModel',coalesce(nullif(e.provider_endpoint_id,''),nullif(e.upstream_model,''),m.model_code))))
            FROM catalog_model m WHERE m.id=e.model_id AND NOT m.deleted AND e.id=? AND ?=ANY(e.protocols) AND NOT e.deleted""",
                api, limitsJson, endpoint, api)

    fun retirePrepaidMediaLimits(endpoint: String, api: String): Int =
        db.update("""UPDATE catalog_endpoint SET last_update_time=clock_timestamp(), prepaid_media_limits=prepaid_media_limits-?::text
            WHERE id=? AND jsonb_exists(prepaid_media_limits,?)""", api, endpoint, api)
}
