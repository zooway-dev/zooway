package org.zooway.control.pricing.sync

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.pricing.CardVersion
import org.zooway.control.pricing.PriceRepo
import org.zooway.control.pricing.Rates
import org.zooway.control.pricing.VersionStamp
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

@Component
internal class PriceSyncManager(private val cards: PriceRepo) {
    @Transactional
    fun apply(items: List<PriceUpdate>, publish: (String, CardVersion, Boolean) -> VersionStamp): Map<String,VersionStamp> {
        if (items.isEmpty() || items.size > 200 || items.distinctBy { it.cardId }.size != items.size)
            badInput(uiText("sync.batch"))
        cards.lockPublication()
        val versions = linkedMapOf<String,VersionStamp>()
        for (item in items) {
            val before = cards.cards(listOf(item.cardId),item.effectiveAt)[item.cardId]
                ?: badInput(uiText("sync.missing"))
            if (item.expectedVersionId != null && item.expectedVersionId != before.versionId)
                conflict(uiText("sync.changed"))
            if (item.currency != before.currency) badInput(uiText("sync.currency"))
            val input = listOfNotNull(item.cacheMiss,item.output,item.cacheHit,item.cacheWrite,item.cacheWrite1h)
            if (input.isEmpty() || input.any { !validAmount(it) }) badInput(uiText("sync.terms"))
            val multiplier = item.multiplier?.let(::positive) ?: before.multiplier
            if (changesUnmappedRate(before,item.merged(Rates()),multiplier))
                badInput(uiText("sync.multiplier"))
            val version = CardVersion(before.currency,item.merged(before.rates),multiplier,item.effectiveAt)
            versions[item.cardId] = publish(item.cardId,version,false)
        }
        cards.auditSync(versions)
        return versions
    }
}
