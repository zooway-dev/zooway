package org.zooway.control.pricing.admin

import org.zooway.control.http.validationMessage
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.id.UuidV7
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.label
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.DiagnosticVersion
import org.zooway.control.pricing.EndpointVersion
import org.zooway.control.pricing.GroupVersion
import org.zooway.control.pricing.PolicyVersion
import org.zooway.control.pricing.PriceChange
import org.zooway.control.pricing.PriceRepo
import org.zooway.control.pricing.TeamVersion
import org.zooway.control.pricing.VersionStamp
import org.zooway.control.pricing.cutoff
import org.zooway.control.pricing.mediaLimitJson
import org.zooway.control.pricing.nativeRateUnit
import org.zooway.control.pricing.validateMediaLimits
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate

internal typealias CheckPriceWindow = (Instant, PriceChange, String) -> Unit

internal data class PricePublicationGuard(
    val createOnly: Boolean = false,
    val expectedCardVersionId: UUID? = null,
    val expectedCatalogRevision: Long? = null,
)

@Component
internal class PricingAdminManager(
    private val tx: TransactionTemplate,
    private val prices: PriceRepo,
    private val catalog: ModelCatalogRepo,
    private val audit: OperatorAuditRepo,
) {
    @Transactional
    fun setMediaLimits(endpoint: String, api: String, limits: MediaPrepaidLimits) {
        validateMediaLimits(api, limits)
        if (catalog.setPrepaidMediaLimits(endpoint, api, mediaLimitJson.writeValueAsString(limits)) == 0)
            badInput("Endpoint does not support this media API")
        audit.auditChange("pricing.media_limits_updated", "endpoint", endpoint, summary = mapOf("api" to api))
    }

    @Transactional
    fun retireMediaLimits(endpoint: String, api: String) {
        val removed = catalog.retirePrepaidMediaLimits(endpoint, api)
        if (removed != 0) audit.auditChange("pricing.media_limits_removed", "endpoint", endpoint, summary = mapOf("api" to api))
    }

    private fun name(value: String): String = label(value, 256).also { if (it != value) badInput("Unexpected surrounding whitespace") }

    private fun checkReferences(table: String, fields: Map<String, String?>) {
        val ids = fields.values.filterNotNull().distinct()
        if (ids.isEmpty()) return
        val found = prices.activeIds(table, ids)
        val missing = fields.entries.firstOrNull { it.value != null && it.value !in found } ?: return
        val key = if (table == "pricing_card") "field.card" else "field.group"
        throw ControlProblem(HttpStatus.CONFLICT, "UNKNOWN_PRICING_REFERENCE", missing.key, validationMessage(key, missing.value))
    }

    private fun currency(value: String?) {
        if (value == null || value.length != 3 || value.any { it !in 'A'..'Z' }) badInput("Expected a three-letter uppercase currency")
    }
    private fun decimal(value: BigDecimal) {
        val normalized = value.stripTrailingZeros()
        if (normalized.signum() < 0 || normalized.scale() > 18 || normalized.precision().toLong() - normalized.scale() > 24) {
            badInput("Expected a nonnegative decimal with up to 24 integer and 18 fractional digits")
        }
    }

    // Check still-outstanding quotes after acquiring the publication lock. Lease grants take
    // the shared form of this lock, so a new grant cannot slip between the check and the insert.
    private fun publish(at: Instant?, change: PriceChange, resource: String, checkWindow: CheckPriceWindow,
                        auditVersion: Boolean = true, guard: PricePublicationGuard = PricePublicationGuard(),
                        cardId: String? = null, insert: (UUID, Timestamp) -> Unit): VersionStamp = tx.execute {
        // Same order as channel import. A route edit or a competing publication must not
        // change the scope or the price between validation and the first binding.
        if (guard.createOnly && change != PriceChange.CARD &&
            (at != null || guard.expectedCatalogRevision == null || guard.expectedCardVersionId == null || cardId == null)) {
            badInput(validationMessage("400.price.binding"))
        }
        if (guard.expectedCatalogRevision != null && catalog.lockRevision() != guard.expectedCatalogRevision) {
            conflict(validationMessage("409.catalog.changed"))
        }
        prices.lockPublication()
        val now = prices.publicationTime()
        if (guard.createOnly && prices.hasPrice(change, resource)) conflict(validationMessage("409.price.exists"))
        if (guard.expectedCardVersionId != null &&
            (cardId == null || prices.cards(listOf(cardId), now)[cardId]?.versionId != guard.expectedCardVersionId)) {
            conflict(validationMessage("409.price.changed"))
        }
        if (at != null && at < now) badInput("A published effective time cannot be backdated")
        // A nanosecond schedule becomes effective at the first representable PostgreSQL instant on or after it.
        val requested = at ?: now
        val floor = cutoff(requested).toInstant()
        val start = if (floor < requested) floor.plusNanos(1_000) else floor
        if (at != null && start > now) checkWindow(start, change, resource)
        val id = UuidV7.create()
        insert(id, Timestamp.from(start))
        if (auditVersion) {
            val team = if (change == PriceChange.TEAM) UUID.fromString(resource) else null
            audit.auditChange("pricing.version_published", "price_version", id, team,
                summary = mapOf("kind" to change.name, "resource" to resource, "effectiveAt" to start.toString()))
        }
        VersionStamp(id, start)
    }

    fun group(id: String, v: GroupVersion, checkWindow: CheckPriceWindow): VersionStamp {
        name(id)
        decimal(v.discount)
        if (v.discount > BigDecimal.ONE) badInput("Discount is the fraction paid, between zero and one")
        return publish(v.effectiveAt,PriceChange.GROUP,id,checkWindow) { version, start ->
            prices.insertGroup(version, start, id, v)
        }
    }

    fun team(teamId: UUID, v: TeamVersion, checkWindow: CheckPriceWindow): VersionStamp {
        v.groupId?.let(::name)
        if (v.tags.size > 128) badInput("Too many contract tags")
        v.tags.forEach(::name)
        return publish(v.effectiveAt,PriceChange.TEAM,teamId.toString(),checkWindow) { version, start ->
            checkReferences("pricing_group", mapOf("groupId" to v.groupId))
            prices.insertTeam(version, start, teamId, v)
        }
    }

    fun card(id: String, v: CardVersion, checkWindow: CheckPriceWindow, auditVersion: Boolean = true,
             guard: PricePublicationGuard = PricePublicationGuard()): VersionStamp {
        name(id)
        currency(v.currency)
        decimal(v.multiplier)
        fun validateRate(rate: BigDecimal) {
            if (rate.compareTo(BigDecimal.ONE.negate()) != 0) decimal(rate)
        }
        v.rates.textRates().forEach(::validateRate)
        for ((key, rate) in v.rates.native) {
            if (nativeRateUnit(key) == null) badInput(validationMessage("field.rate", key))
            validateRate(rate)
        }
        return publish(v.effectiveAt,PriceChange.CARD,id,checkWindow,auditVersion,guard) { version, start ->
            prices.insertCard(version, start, id, v)
        }
    }

    fun endpoint(id: String, purpose: String, v: EndpointVersion, checkWindow: CheckPriceWindow, auditVersion: Boolean = true,
                 guard: PricePublicationGuard = PricePublicationGuard()): VersionStamp {
        name(id)
        if (purpose !in setOf("PURCHASE", "SALE")) badInput("Unknown endpoint price purpose")
        decimal(v.multiplier)
        when (v.mode) {
            "CARD" -> {
                name(v.cardId ?: badInput("Missing price card"))
                if (v.currency != null || v.multiplier.compareTo(BigDecimal.ONE) != 0) badInput("Direct pricing takes currency and multiplier from the card")
            }
            "COST_PLUS" -> {
                currency(v.currency)
                if (purpose != "SALE" || v.cardId != null) badInput("Cost-plus is an endpoint sale price")
            }
            else -> badInput("Unknown endpoint pricing mode")
        }
        val change = if (purpose=="SALE") PriceChange.SALE_ENDPOINT else PriceChange.PURCHASE_ENDPOINT
        return publish(v.effectiveAt,change,id,checkWindow,auditVersion,guard,v.cardId) { version, start ->
            checkReferences("pricing_card", mapOf("cardId" to v.cardId))
            prices.insertEndpoint(version, start, id, purpose, v)
        }
    }

    fun diagnostic(model: String, v: DiagnosticVersion, guard: PricePublicationGuard,
                   checkWindow: CheckPriceWindow, eligible: (Instant) -> Boolean): VersionStamp {
        name(model)
        name(v.cardId)
        if (!guard.createOnly) badInput(validationMessage("400.price.binding"))
        return publish(null, PriceChange.DIAGNOSTIC, model, checkWindow, auditVersion = false,
            guard = guard, cardId = v.cardId) { version, start ->
            if (!eligible(start.toInstant())) conflict(validationMessage("409.price.diagnostic"))
            prices.insertDiagnostic(version, start, model, v)
            audit.auditChange("pricing.version_published", "price_version", version, v.teamId,
                summary = mapOf("kind" to PriceChange.DIAGNOSTIC.name, "resource" to model, "effectiveAt" to start.toInstant(),
                    "cardId" to v.cardId, "cardVersion" to guard.expectedCardVersionId, "teamTermsVersion" to v.expectedTermsVersionId))
        }
    }

    fun policy(model: String, v: PolicyVersion, checkWindow: CheckPriceWindow,
               guard: PricePublicationGuard = PricePublicationGuard()): VersionStamp {
        name(model)
        if (v.undeliveredPolicy !in setOf("WAIVE", "REVIEW")) badInput("Unknown undelivered request policy")
        if (v.guestMode !in setOf("NONE", "FIXED_LIST", "ENDPOINT_LIST") || (v.guestMode == "FIXED_LIST") != (v.guestCardId != null)) {
            badInput("Fixed guest list pricing requires a public price card")
        }
        v.guestCardId?.let(::name)
        if (v.rules.size > 256 || v.rules.map { it.id }.distinct().size != v.rules.size) badInput("Invalid or duplicate pricing rules")
        v.rules.forEach { rule ->
            name(rule.id)
            rule.groupId?.let(::name)
            rule.tag?.let(::name)
            rule.cardId?.let(::name)
            if (rule.groupId != null && rule.tag != null) badInput("A pricing selector takes a group or a tag")
            if (rule.mode !in setOf("FIXED_LIST", "ENDPOINT_LIST", "CONTRACT_NET") || (rule.mode == "ENDPOINT_LIST") != (rule.cardId == null)) {
                badInput("Invalid rule mode or price card")
            }
        }
        val singleCard = v.rules.singleOrNull()?.cardId?.takeIf { v.guestMode == "NONE" }
        return publish(v.effectiveAt,PriceChange.MODEL,model,checkWindow,guard = guard,cardId = singleCard) { version, start ->
            val cards = v.rules.mapIndexed { i, rule -> "rules[$i].cardId" to rule.cardId }.toMap() + ("guestCardId" to v.guestCardId)
            val groups = v.rules.mapIndexed { i, rule -> "rules[$i].groupId" to rule.groupId }.toMap()
            checkReferences("pricing_card", cards)
            checkReferences("pricing_group", groups)
            prices.insertPolicy(version, start, model, v)
        }
    }
}
