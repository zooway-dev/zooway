package org.zooway.control.pricing

import org.zooway.control.audit.auditChange
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

// A publisher and a grant can each read before the other commits. A PG transaction lock makes
// the new rate and its quoted cutoff visible in one order across Control pods. Grants share
// the lock. Only a price publication takes it exclusively. No model call happens inside it.
private const val PRICE_LOCK = "'pricing_policy_version'::regclass::oid::int,0"
internal fun JdbcTemplate.lockLeaseQuotation() = execute("SELECT pg_advisory_xact_lock_shared($PRICE_LOCK)")
internal fun JdbcTemplate.lockPricePublication() = execute("SELECT pg_advisory_xact_lock($PRICE_LOCK)")

@Repository
internal class PriceRepo(private val db: JdbcTemplate) {
    fun cards(ids: Collection<String>, effectiveAt: Instant? = null) = db.publishedCards(ids, effectiveAt)
    fun publicationTime() = db.publicationTime()
    fun activeIds(table: String, ids: List<String>) = db.activePriceIds(table, ids)

    // Share the existing publication lock with manual pricing and lease quotation. No network calls run here.
    fun lockPublication() = db.lockPricePublication()

    // Include scheduled prices. Reusing a retired card ID could reactivate a previous binding.
    fun hasPrice(change: PriceChange, id: String): Boolean {
        val existing = when (change) {
            PriceChange.CARD -> "SELECT FROM pricing_card WHERE id=?"
            PriceChange.PURCHASE_ENDPOINT -> "SELECT FROM pricing_endpoint_version WHERE endpoint_id=? AND purpose='PURCHASE' AND NOT deleted"
            PriceChange.SALE_ENDPOINT -> "SELECT FROM pricing_endpoint_version WHERE endpoint_id=? AND purpose='SALE' AND NOT deleted"
            PriceChange.MODEL -> "SELECT FROM pricing_policy_version WHERE public_model=? AND NOT deleted"
            PriceChange.DIAGNOSTIC -> """SELECT FROM pricing_diagnostic_version v
                JOIN operator_system_state s ON s.singleton AND NOT s.deleted AND s.diagnostic_team_id=v.team_id
                WHERE v.public_model=? AND NOT v.deleted"""
            else -> error("Unsupported price publication")
        }
        return db.queryForObject("SELECT EXISTS ($existing)", Boolean::class.java, id) == true
    }

    fun auditSync(versions: Map<String,VersionStamp>) = db.auditChange("pricing.cards_synced","price_card","batch",
        summary = mapOf("count" to versions.size, "versions" to versions.mapValues { it.value.versionId }))

    fun insertGroup(version: UUID, start: Timestamp, id: String, v: GroupVersion) {
        db.update("INSERT INTO pricing_group(id) VALUES (?) ON CONFLICT(id) DO UPDATE SET last_update_time=clock_timestamp(), deleted=false WHERE pricing_group.deleted", id)
        db.update("INSERT INTO pricing_group_version(version_id,group_id,effective_at,discount) VALUES (?,?,?,?)", version, id, start, v.discount)
    }

    fun insertTeam(version: UUID, start: Timestamp, teamId: UUID, v: TeamVersion) {
        db.update("INSERT INTO pricing_team_terms(version_id,team_id,effective_at,group_id,tags) VALUES (?,?,?,?,?::text[])",
            version, teamId, start, v.groupId.orEmpty(), v.tags.sorted().toTypedArray())
    }

    fun insertCard(version: UUID, start: Timestamp, id: String, v: CardVersion) {
        db.update("INSERT INTO pricing_card(id) VALUES (?) ON CONFLICT(id) DO UPDATE SET last_update_time=clock_timestamp(), deleted=false WHERE pricing_card.deleted", id)
        db.update("""INSERT INTO pricing_card_version(version_id,card_id,effective_at,currency,cache_hit,cache_miss,cache_write,cache_write_1h,output,multiplier,native_rates)
            VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb)""", version, id, start, v.currency, v.rates.cacheHit ?: -1, v.rates.cacheMiss ?: -1,
            v.rates.cacheWrite ?: -1, v.rates.cacheWrite1h ?: -1, v.rates.output ?: -1, v.multiplier, v.rates.nativeJson())
    }

    fun insertEndpoint(version: UUID, start: Timestamp, id: String, purpose: String, v: EndpointVersion) {
        db.update("""INSERT INTO pricing_endpoint_version(version_id,endpoint_id,purpose,effective_at,mode,card_id,currency,multiplier)
            VALUES (?,?,?,?,?,?,?,?)""", version, id, purpose, start, v.mode, v.cardId.orEmpty(), v.currency.orEmpty(), v.multiplier)
    }

    fun insertPolicy(version: UUID, start: Timestamp, model: String, v: PolicyVersion) {
        db.update("""INSERT INTO pricing_policy_version
            (version_id,public_model,effective_at,guest_mode,guest_card_id,undelivered_policy,rules)
            VALUES (?,?,?,?,?,?,?::jsonb)""", version, model, start, v.guestMode, v.guestCardId.orEmpty(),
            v.undeliveredPolicy, v.rules.storedRules())
    }

    fun insertDiagnostic(version: UUID, start: Timestamp, model: String, v: DiagnosticVersion) {
        db.update("""INSERT INTO pricing_diagnostic_version(version_id,team_id,public_model,card_id,effective_at)
            VALUES (?,?,?,?,?)""", version, v.teamId, model, v.cardId, start)
    }
}
