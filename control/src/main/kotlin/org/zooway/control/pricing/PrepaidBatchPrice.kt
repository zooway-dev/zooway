package org.zooway.control.pricing

import java.math.BigDecimal

internal data class BatchUnitPrices(val currency: String, val input: BigDecimal, val output: BigDecimal)
internal data class BatchPriceCheck(val issues: Map<String, String>, val prices: BatchUnitPrices?)

internal fun checkBatchRates(scope: String, tariff: Tariff?, issues: MutableMap<String, String>) {
    if (tariff == null) {
        issues["$scope.price"] = "Publish an effective $scope price for this Batch route"
        return
    }
    if (tariff.defaultUnitPrice == null && tariff.rates.cacheHit == null) issues["$scope.rates.cacheHit"] = "Set the cached input rate"
    if (tariff.defaultUnitPrice == null && tariff.rates.cacheMiss == null) issues["$scope.rates.cacheMiss"] = "Set the uncached input rate"
    if (tariff.defaultUnitPrice == null && tariff.rates.output == null) issues["$scope.rates.output"] = "Set the output rate"
}

internal fun batchUnitPrices(tariff: Tariff, discount: BigDecimal): BatchUnitPrices {
    val rates = tariff.rates
    val miss = checkNotNull(rates.cacheMiss ?: tariff.defaultUnitPrice)
    val maximum = maxOf(miss, checkNotNull(rates.cacheHit ?: tariff.defaultUnitPrice), rates.cacheWrite ?: miss, rates.cacheWrite1h ?: miss)
    val perToken = (tariff.multiplier * discount).movePointLeft(6)
    return BatchUnitPrices(tariff.currency, maximum * perToken, checkNotNull(rates.output ?: tariff.defaultUnitPrice) * perToken)
}
