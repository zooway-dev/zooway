package org.zooway.control.pricing.sync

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
            badInput("每批须指定 1–200 张不同的目标价卡。")
        cards.lockPublication()
        val versions = linkedMapOf<String,VersionStamp>()
        for (item in items) {
            val before = cards.cards(listOf(item.cardId),item.effectiveAt)[item.cardId]
                ?: badInput("目标价卡尚无生效版本，请先创建价卡。")
            if (item.expectedVersionId != null && item.expectedVersionId != before.versionId)
                conflict("目标价卡版本已变化，请重新预览。")
            if (item.currency != before.currency) badInput("发布币种须与目标价卡一致，请在预览时换汇。")
            val input = listOfNotNull(item.cacheMiss,item.output,item.cacheHit,item.cacheWrite,item.cacheWrite1h)
            if (input.isEmpty() || input.any { !validAmount(it) }) badInput("请提供至少一个有效的每百万 token 单价。")
            val multiplier = item.multiplier?.let(::positive) ?: before.multiplier
            if (changesUnmappedRate(before,item.merged(Rates()),multiplier))
                badInput("调整整卡倍率会影响未同步费项，请保留原倍率，或在手工价卡发布中核实。")
            val version = CardVersion(before.currency,item.merged(before.rates),multiplier,item.effectiveAt)
            versions[item.cardId] = publish(item.cardId,version,false)
        }
        cards.auditSync(versions)
        return versions
    }
}
