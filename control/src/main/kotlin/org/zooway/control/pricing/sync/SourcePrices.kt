package org.zooway.control.pricing.sync

import org.zooway.common.i18n.uiText
import org.zooway.control.pricing.Rates
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

internal data class SourcePrice(val provider: String, val modelId: String, val rates: Rates?, val reason: String = "")

internal object SourcePrices {
    private val json = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
    private val million = BigDecimal("1000000")
    private val openFields = setOf("prompt","completion","input_cache_read","input_cache_write","input_cache_write_1h")
    private val devFields = setOf("input","output","cache_read","cache_write","cache_write_1h")

    fun read(source: String, bytes: ByteArray): List<SourcePrice> {
        val root = try { json.readTree(bytes) } catch (_: Exception) { invalid() }
        if (root == null || !root.isObject) invalid()
        val rows = when (source) {
            "openrouter" -> array(root).map { open(it) }
            "models_dev" -> root.properties().flatMap { (provider, data) ->
                val models = data.path("models")
                if (!models.isObject) invalid()
                models.properties().map { (_,model) -> dev(provider,model) }
            }
            "oneapi" -> {
                if (root.has("success") && !root.path("success").asBoolean(false)) invalid()
                array(root).map { one(it,root.path("group_ratio")) }
            }
            else -> invalid()
        }
        if (rows.size > 30000 || rows.distinctBy { it.provider to it.modelId }.size != rows.size) invalid()
        return rows.sortedWith(compareBy(SourcePrice::provider, SourcePrice::modelId))
    }

    private fun array(doc: JsonNode) = doc.path("data").takeIf { it.isArray }?.values() ?: invalid()
    private fun name(node: JsonNode, field: String) = node.path(field).let {
        if (it.isString) it.stringValue().takeIf { value -> value.length in 1..512 && value.none(Char::isISOControl) } ?: invalid()
        else invalid()
    }
    private fun invalid(): Nothing = throw ResponseStatusException(HttpStatus.BAD_GATEWAY,uiText("sync.invalid"))
    private class UnsupportedRate : RuntimeException()

    private fun amount(node: JsonNode, key: String): BigDecimal? {
        val value = node.get(key) ?: return null
        if (value.isNull) return null
        val raw = when {
            value.isString -> value.stringValue()
            value.isNumber -> value.asString()
            else -> throw UnsupportedRate()
        }
        val price = raw.takeIf { it.length <= 100 }?.toBigDecimalOrNull() ?: throw UnsupportedRate()
        if (price.signum() < 0 || price.scale() !in -60..60 || price.precision() > 60) throw UnsupportedRate()
        return price
    }

    private fun extraRates(price: JsonNode, flat: Set<String>): Boolean = price.properties().any { (k,v) ->
        k !in flat && !v.isNull && when {
            v.isContainer -> !v.isEmpty
            v.isNumber || v.isString -> amount(price,k)?.signum() != 0
            else -> true
        }
    }

    private fun extract(id: String, provider: String = "", build: () -> Rates): SourcePrice {
        val rates = try { build() } catch (_: UnsupportedRate) { null }
        return if (rates?.cacheMiss == null || rates.output == null || rates.textRates().any { !validAmount(it) })
            SourcePrice(provider,id,null,uiText("sync.review"))
        else SourcePrice(provider,id,rates)
    }

    private fun open(model: JsonNode) = extract(name(model,"id")) {
        val p = model.path("pricing")
        if (!p.isObject || extraRates(p,openFields) || model.path("pricing_overrides").size() > 0) throw UnsupportedRate()
        Rates(amount(p,"input_cache_read"),amount(p,"prompt"),amount(p,"completion"),
            amount(p,"input_cache_write"),amount(p,"input_cache_write_1h")).scaled(million)
    }

    private fun dev(provider: String,model: JsonNode) = extract(name(model,"id"),provider) {
        val p = model.path("cost")
        if (!p.isObject || extraRates(p,devFields)) throw UnsupportedRate()
        Rates(amount(p,"cache_read"),amount(p,"input"),amount(p,"output"),amount(p,"cache_write"),amount(p,"cache_write_1h"))
    }

    private fun differentGroupPrices(groups: JsonNode, rates: JsonNode): Boolean {
        if (!rates.isObject) return false
        val names = if (groups.isArray) groups.values().map { if (it.isString) it.stringValue() else throw UnsupportedRate() }
            else emptyList()
        val relevant = if (names.isEmpty() || "all" in names) rates.propertyNames() else names
        return relevant.any { amount(rates,it)?.compareTo(BigDecimal.ONE)?.let { comparison -> comparison != 0 } == true }
    }

    private fun one(model: JsonNode, groupRates: JsonNode) = extract(name(model,"model_name")) {
        if (amount(model,"quota_type")?.signum() != 0 || model.path("billing_mode").asString("") !in setOf("","ratio") ||
            model.path("billing_expr").asString("").isNotBlank() || model.path("tiered_expr").asString("").isNotBlank() ||
            model.path("billing_plugin_variants").size() > 0 || model.path("billing_usage_schema").size() > 0 ||
            listOf("image_ratio","audio_ratio","audio_completion_ratio").any { amount(model,it) != null } ||
            differentGroupPrices(model.path("enable_groups"),groupRates))
            throw UnsupportedRate()
        val base = amount(model,"model_ratio")?.multiply(BigDecimal("2")) ?: throw UnsupportedRate()
        Rates(amount(model,"cache_ratio")?.multiply(base),base,amount(model,"completion_ratio")?.multiply(base),
            amount(model,"create_cache_ratio")?.multiply(base))
    }
}
