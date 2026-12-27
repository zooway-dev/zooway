package org.zooway.control.catalog.imports

import org.zooway.control.catalog.BEDROCK_CONVERSE
import org.zooway.control.catalog.CatalogEndpoint
import org.zooway.control.catalog.catalogId
import org.zooway.control.catalog.CatalogParty
import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.catalog.channel.CatalogChannelManager
import org.zooway.control.catalog.channel.ManagedKeyChange
import org.zooway.control.catalog.convertibleChatProtocols
import org.zooway.control.catalog.ImportReport
import org.zooway.control.catalog.ImportResult
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.importMessage
import org.zooway.control.http.importReason
import org.zooway.control.http.validationMessage
import org.zooway.control.pricing.EndpointVersion
import org.zooway.control.pricing.PricingQuery
import org.zooway.control.pricing.Rates
import org.zooway.control.pricing.admin.PricingAdminManager
import org.zooway.control.pricing.prepaidImageApis
import org.zooway.control.pricing.prepaidMediaApis
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@Service
internal class ChannelImportService(
    private val revisions: CatalogRevisionManager,
    private val channels: CatalogChannelManager,
    private val query: ChannelImportQuery,
    private val repo: ModelCatalogRepo,
    private val versions: PricingAdminManager,
    private val pricing: PricingQuery,
    private val mapper: ObjectMapper,
) {
    private val protocols = convertibleChatProtocols + prepaidMediaApis + setOf(BEDROCK_CONVERSE, "ark-system-one", "openai-batch", "dashscope-realtime")

    fun execute(body: ChannelImportRequest, rows: List<ImportResult>): ImportReport {
        val duplicates = rows.groupingBy { it.kind to it.id }.eachCount().filterValues { it > 1 }.keys
        val credentials = mutableListOf<Map<String, String>>()
        val deployments = mutableMapOf<String, String>()
        fun audit() {
            val summary = buildMap<String, Any> {
                put("itemCount", rows.size)
                if (credentials.isNotEmpty()) put("credentials", credentials)
            }
            repo.audit("catalog.channels_imported", "channel_import", "", summary = summary)
        }
        return revisions.importChannels(body.dryRun, rows, body.expectedRevision, ::audit) { row ->
            evaluate(row, body.items[row.index], (row.kind to row.id) in duplicates, deployments) { change ->
                credentials += change.summary() + mapOf("kind" to row.kind.orEmpty(), "id" to row.id.orEmpty())
            }
        }
    }

    private fun evaluate(row: ImportResult, item: JsonNode, duplicate: Boolean, deployments: MutableMap<String, String>,
                         onCredential: (ManagedKeyChange) -> Unit): ImportResult {
        val error = try {
            if (duplicate) badInput("Duplicate kind and ID within import")
            val id = row.id ?: badInput("Missing id")
            if (catalogId(id) != id || id.startsWith('/')) badInput("Invalid id")
            val config = item.get("config")?.takeIf { it.isObject } ?: badInput("Expected a config object")
            if (item.propertyNames().any { it !in fields }) badInput("Unknown import item field")
            when (row.kind) {
                "provider" -> {
                    if (item.hasNonNull("purchaseCardId") || item.hasNonNull("saleCardId")) badInput("Price cards belong to endpoints")
                    if (query.providerExists(id)) badInput("ID already exists")
                    val party = decode(config, CatalogParty::class.java)
                    if (party.logoUrl != null) badInput("logoUrl belongs to a model vendor")
                    channels.provider(id, party) { deployments[id] = it }?.let(onCredential)
                }
                "endpoint" -> endpoint(id, config, item, deployments, onCredential)
                else -> badInput("Expected kind provider or endpoint")
            }
            null
        } catch (failure: ResponseStatusException) {
            failure.importReason() ?: importMessage("item")
        } catch (_: JacksonException) {
            importMessage("config")
        } catch (_: DataIntegrityViolationException) {
            importMessage("association")
        }
        return row.copy(valid = error == null, error = error)
    }

    private fun endpoint(id: String, config: JsonNode, item: JsonNode, deployments: Map<String, String>, onCredential: (ManagedKeyChange) -> Unit) {
        if (query.endpointExists(id)) badInput("ID already exists")
        val input = decode(config, CatalogEndpoint::class.java)
        val deployment = deployments[input.providerId]
        if (deployment != null && input.upstreamModel != null && deployment != input.upstreamModel)
            badInput(validationMessage("400.catalog.azureDeployment"))
        val value = if (deployment == null) input else input.copy(upstreamModel = deployment)
        if (!query.activeProvider(value.providerId ?: badInput("Missing providerId"))) badInput("Unknown or retired providerId")
        if (!query.activeModel(value.modelId ?: badInput("Missing modelId"))) badInput("Unknown or retired modelId")
        val nativeProtocols = value.protocols.orEmpty()
        if (nativeProtocols.any { it.trim().lowercase() !in protocols }) badInput("Unknown native protocol")
        channels.endpoint(id, value, onCredential)
        for ((field, purpose) in mapOf("purchaseCardId" to "PURCHASE","saleCardId" to "SALE")) {
            if (!item.hasNonNull(field)) continue
            val card = importText(item,field) ?: badInput(importMessage("card", field))
            val rates = query.activeCard(card) ?: badInput(importMessage("inactive", field))
            for (protocol in nativeProtocols) if (purpose == "SALE" && !hasApplicableRate(rates,protocol.trim().lowercase()))
                badInput(importMessage("rate", field, protocol))
            versions.endpoint(id, purpose, EndpointVersion(cardId=card), pricing::checkPriceWindow, auditVersion = false)
        }
    }

    private fun hasApplicableRate(rates: Rates, protocol: String): Boolean {
        val units = rates.native.keys
        return when (protocol) {
            in prepaidImageApis -> units.any { it=="imageOutput" || it.startsWith("imageOutput.") }
            "dashscope-video" -> units.any { it=="videoSecond" || it.startsWith("videoSecond.") }
            "ark-video" -> units.any { it.startsWith("videoOutputTokens.") }
            "dashscope-realtime" -> units.any { it in setOf("audioInput","audioOutput","textInput","textOutput") }
            "openai-embeddings" -> "inferenceCall" in units || "textInput" in units || "cachedTextInput" in units
            "cohere-rerank" -> "inferenceCall" in units || "rerankSearchUnit" in units
            "openai-audio-speech" -> "inferenceCall" in units || "speechCharacter" in units
            "openai-audio-transcriptions","openai-audio-translations" -> units.any { it in setOf("inferenceCall","transcriptionSecond","audioInput","textInput","textOutput") }
            else -> rates.textRates().isNotEmpty() || units.any { it.endsWith(".cacheMiss") || it.endsWith(".output") }
        }
    }

    private fun <T> decode(node: JsonNode, type: Class<T>): T = mapper.readerFor(type)
        .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(node)
    private companion object { val fields = setOf("kind","id","config","purchaseCardId","saleCardId") }
}
