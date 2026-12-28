package org.zooway.control.config

import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.json.JsonMapper

// Signup and quote preview both need the configured names in the same SQL snapshot as publication eligibility.
internal const val CONFIGURED_PERSONAL_MODELS = """(
    SELECT ARRAY(SELECT jsonb_array_elements_text(value->'defaultPersonalModels')) AS default_personal_models
    FROM system_config WHERE config_key='site' AND NOT deleted)"""

// Outbound policy checks must see the active API-key aliases in the catalog write transaction.
internal const val MODEL_KEY_HEADER_NAMES = """SELECT ARRAY(
    SELECT jsonb_array_elements_text(value->'additionalKeyHeaders')) AS key_headers
    FROM system_config WHERE config_key='site' AND NOT deleted"""

// The catalog must check the exact versions referenced by providers and endpoints in one snapshot.
internal const val CREDENTIAL_KEY_CHECKS = """(
    SELECT k.version,k.entry->>'keyCheck' AS key_check
    FROM system_config c CROSS JOIN LATERAL jsonb_each(c.value) k(version,entry)
    WHERE c.config_key='credential_keys' AND NOT c.deleted AND NOT (k.entry->>'deleted')::boolean)"""

internal enum class SystemPolicy(val key: String) {
    TURNSTILE("turnstile"), REFERRAL("referral_policy"), CHECKIN("checkin_policy")
}

// Policy amounts used to be NUMERIC. Avoid a Double round-trip and keep the original decimal scale.
private val json = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).build()

@Repository
internal class SystemConfigRepo(private val db: JdbcTemplate) {
    fun registerKey(version: String, check: String): String {
        fun registered() = db.query("""SELECT value->?::text->>'keyCheck' FROM system_config
            WHERE config_key='credential_keys' AND NOT deleted AND NOT (value->?::text->>'deleted')::boolean""",
            { row, _ -> row.getString(1) }, version, version).singleOrNull()
        registered()?.let { return it }

        // Non-catalog credentials share this registry. Only first use locks the registry row until the
        // caller commits. A competing replica must verify the winner's HMAC, never replace it.
        val added = db.update("""UPDATE system_config SET last_update_time=clock_timestamp(),
            value=value || jsonb_build_object(?::text,jsonb_build_object('keyCheck',?::text,
                'createTime',statement_timestamp(),'lastUpdateTime',statement_timestamp(),'deleted',false))
            WHERE config_key=(SELECT config_key FROM system_config WHERE config_key='credential_keys'
                AND NOT deleted FOR UPDATE) AND NOT jsonb_exists(value,?::text)""", version, check, version)
        return if (added == 1) check else checkNotNull(registered())
    }

    fun policy(key: SystemPolicy, lock: Boolean = false): JsonNode {
        // Partial edits validate fields together. Only competing writers of this policy wait until
        // commit, otherwise both could validate old values and overwrite each other's changes.
        val suffix = if (lock) " FOR UPDATE" else ""
        return db.queryForObject("SELECT value FROM system_config WHERE config_key=? AND NOT deleted" + suffix,
            { row, _ -> json.readTree(row.getString(1)) }, key.key)!!
    }

    fun savePolicy(key: SystemPolicy, value: Map<String, Any>) {
        db.update("""UPDATE system_config SET value=value || ?::jsonb,last_update_time=clock_timestamp()
            WHERE config_key=? AND NOT deleted""", json.writeValueAsString(value), key.key)
    }

    // Check the marker in the UPDATE so a concurrent operator save always wins.
    fun initializeSiteName(name: String) {
        db.update("""UPDATE system_config
            SET value=value || jsonb_build_object('siteName',?::text),last_update_time=clock_timestamp()
            WHERE config_key='site' AND NOT deleted
              AND NOT coalesce((value->>'siteNameCustomized')::boolean,false)
              AND value->>'siteName' IS DISTINCT FROM ?""", name, name)
    }

    // The site row also holds the installation secret. Read only the fields each caller needs.
    fun site(signedIn: Boolean = false) = siteFields(signedIn, includeChannels = false)

    fun adminSite() = siteFields(signedIn = true, includeChannels = true)

    private fun siteFields(signedIn: Boolean, includeChannels: Boolean): Map<String, Any?> {
        val fields = db.queryForMap("""SELECT value->>'siteName' AS "siteName",
        value->>'siteSubtitle' AS "siteSubtitle",value->>'logoUrl' AS "logoUrl",value->>'faviconUrl' AS "faviconUrl",
        value->>'footerText' AS "footerText",value->>'termsUrl' AS "termsUrl",value->>'privacyUrl' AS "privacyUrl",
        value->>'supportUrl' AS "supportUrl",value->>'tenantGuideUrl' AS "tenantGuideUrl",
        (value->>'hideTenantGuide')::boolean AS "hideTenantGuide",
        EXISTS (SELECT FROM jsonb_array_elements(value->'supportChannels') channel
                WHERE ? OR channel->'guestVisible' = 'true'::jsonb) AS "hasSupportChannels",
        CASE WHEN ? THEN value->>'supportChannels' END AS "supportChannels"
        FROM system_config WHERE config_key='site' AND NOT deleted""", signedIn, includeChannels)
        val channels = fields["supportChannels"] as? String
        if (channels != null) fields["supportChannels"] = json.readTree(channels)
        return fields.filterValues { it != null }
    }

    fun supportChannels(signedIn: Boolean): List<JsonNode> = db.query("""
        SELECT channel::text FROM system_config
        CROSS JOIN LATERAL jsonb_array_elements(value->'supportChannels') WITH ORDINALITY AS channels(channel,position)
        WHERE config_key='site' AND NOT deleted AND (? OR channel->'guestVisible' = 'true'::jsonb)
        ORDER BY position""", { row, _ -> json.readTree(row.getString(1)) }, signedIn)

    fun sitePreset(): String? = db.queryForObject("""SELECT value->>'sitePreset' FROM system_config
        WHERE config_key='site' AND NOT deleted""", String::class.java)

    fun navigationDefaults(): JsonNode = db.queryForObject("""
        SELECT coalesce(value->'navigationDefaults','{}'::jsonb)
        FROM system_config WHERE config_key='site' AND NOT deleted""") { row, _ -> json.readTree(row.getString(1)) }!!

    fun saveNavigationDefaults(revision: String, next: Map<String, Any>): Boolean =
        db.update("""UPDATE system_config SET last_update_time=clock_timestamp(),
            value=value || jsonb_build_object('navigationDefaults',?::jsonb)
            WHERE config_key='site' AND NOT deleted AND coalesce(value->'navigationDefaults'->>'revision','0')=?""",
            json.writeValueAsString(next), revision) == 1

    // All consumers on a Control instance share the installation's immutable probe key.
    val modelApiProbeKey: UUID by lazy(LazyThreadSafetyMode.PUBLICATION) { probeKey() }

    fun probeKey(): UUID = db.queryForObject("""SELECT (value->>'probeKey')::uuid FROM system_config
        WHERE config_key='site' AND NOT deleted""", UUID::class.java)!!

    fun baseUrl(): String = db.queryForObject("""SELECT value->>'baseUrl' FROM system_config
        WHERE config_key='site' AND NOT deleted""", String::class.java)!!

    fun additionalKeyHeaders(): List<String> = db.queryForObject(MODEL_KEY_HEADER_NAMES) { row, _ ->
        val headers = row.getArray(1)
        try { (headers.array as Array<*>).filterIsInstance<String>() } finally { headers.free() }
    }

    fun dashboards(): JsonNode = db.query("""SELECT value->'externalDashboards' FROM system_config
        WHERE config_key='site' AND NOT deleted""") { row, _ -> json.readTree(row.getString(1)) }
        .singleOrNull() ?: json.createArrayNode()

    // Merge in PostgreSQL against the current row so a concurrent header change cannot undo a site edit.
    fun patchSite(changes: Map<String, Any?>) {
        db.update("""UPDATE system_config SET value=value || ?::jsonb,last_update_time=clock_timestamp()
            WHERE config_key='site' AND NOT deleted""", json.writeValueAsString(changes.filterValues { it != null }))
    }

    // options is the site's static publication projection, never request input. Keep the eligibility
    // check in the UPDATE so a separate read cannot grant a withdrawn model.
    fun savePersonalModels(models: List<String>, options: String): Boolean {
        val names = models.toTypedArray()
        return db.update("""UPDATE system_config SET value=value || jsonb_build_object('defaultPersonalModels',?::text[]),
            last_update_time=clock_timestamp() WHERE config_key='site' AND NOT deleted AND NOT EXISTS (
                SELECT FROM unnest(?::text[]) requested(name)
                LEFT JOIN $options p ON p.public_model=requested.name AND p.eligible
                WHERE p.public_model IS NULL)""", names, names) == 1
    }
}
