package org.zooway.control.catalog

import org.zooway.common.catalog.RuntimeCatalog
import tools.jackson.databind.JsonNode
import java.time.LocalDate

/** Rows in the packaged factory catalog, in their declared model and endpoint order. */
internal class FactoryCatalog private constructor(private val seed: JsonNode) {
    val providers = seed["providers"].properties().map { (id, name) -> arrayOf<Any>(id, text(name)) }
    private val modelNodes = seed["models"].values()
    val vendors = seed["vendors"].properties().map { (id, name) -> arrayOf<Any>(id, text(name)) }
    val models = mutableListOf<Array<Any>>()
    val endpoints = mutableListOf<Array<Any>>()
    val publications = mutableListOf<Array<Any>>()
    val links = mutableListOf<Array<Any>>()

    // The Beijing Chat adapter accepts system messages but rejects developer roles.
    // This is seed data only: an operator's saved choice always wins on refresh or restart.
    private val beijingChat = catalogJson.writeValueAsString(
        RuntimeCatalog.Compat(emptyList(), listOf("role: developer -> system"), false))

    init { modelNodes.forEach(::addModel) }

    private fun profiles(contract: String, apis: Set<String>) = catalogJson.writeValueAsString(
        seed["contracts"][contract].properties().filter { it.key in apis }.associate { it.key to text(it.value) })

    private fun addModel(model: JsonNode) {
        val id = text(model["id"])
        val candidates = model["endpoints"].values()
        val apisByEndpoint = candidates.associate { endpoint ->
            text(endpoint["id"]) to endpoint["protocols"].values().map(::text).toSet()
        }
        val apis = apisByEndpoint.values.flatten().toSet()
        val category = when {
            apis.any { it in setOf("ark-images", "openai-images", "dashscope-image-sync", "dashscope-image-async") } -> "image"
            apis.any { it in setOf("dashscope-video", "ark-video") } -> "video"
            "dashscope-realtime" in apis -> "audio"
            else -> "chat"
        }
        fun labels(field: String) = model.path(field).values().map(::text).toTypedArray()
        val release = model.get("release")?.let(::text)
        models.add(arrayOf(id, text(model["vendor"]), id, model.get("displayName")?.let(::text) ?: id, category,
            release?.takeIf { it.length == 10 }?.let(LocalDate::parse) ?: LocalDate.EPOCH, release?.takeIf { it.length == 7 }.orEmpty(),
            labels("tags"), labels("inputModalities"), labels("outputModalities"), labels("capabilities"),
            model.get("description")?.let(::text).orEmpty(), model.get("documentationUrl")?.let(::text).orEmpty()))

        for (endpoint in candidates) {
            val key = text(endpoint["id"])
            val supported = apisByEndpoint.getValue(key)
            val provider = text(endpoint["provider"])
            val compat = if (provider == "bailian-beijing" && "openai-chat" in supported) beijingChat else "{}"
            endpoints.add(arrayOf(key, provider, id, endpoint.get("upstreamModel")?.let(::text) ?: id, supported.toTypedArray(),
                endpoint.get("profile")?.let(::text).orEmpty(), profiles(text(endpoint["contract"]), supported),
                streamUsageSetting(endpoint.get("requestStreamUsage")?.booleanValue()?.takeIf { "openai-chat" in supported }), compat))
        }

        addPublication(id, id, text(model["contract"]), apisByEndpoint.keys.toList(), apisByEndpoint)
        for (alias in model.path("aliases")) {
            addPublication(id, text(alias["name"]), text(alias["contract"]), listOf(text(alias["endpoint"])), apisByEndpoint)
        }
    }

    private fun addPublication(model: String, name: String, contract: String, candidates: List<String>, apis: Map<String, Set<String>>) {
        val supported = candidates.flatMap { apis.getValue(it) }.toSet()
        publications.add(arrayOf(name, model, emptyArray<String>(), emptyArray<String>(), profiles(contract, supported)))
        // Links define route order only. PublicationRepo.seedFactory keeps public_quote off for all, including Batch.
        candidates.forEachIndexed { order, endpoint -> links.add(arrayOf(name, endpoint, model, order)) }
    }

    companion object {
        fun load(): FactoryCatalog = requireNotNull(FactoryCatalog::class.java.getResourceAsStream("/db/catalog/factory-2026-11.json")).use {
            FactoryCatalog(catalogJson.readTree(it))
        }

        private fun text(node: JsonNode?): String = node?.takeIf { it.isString }?.stringValue()
            ?: error("Expected a string in the factory catalog")
    }
}
