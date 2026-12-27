package org.zooway.control.catalog.channel

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.catalog.catalogJson
import org.zooway.control.catalog.chatCapabilities
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.http.missing
import java.time.Instant
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

@Service
internal class EndpointDiagnosticService(
    private val revisions: CatalogRevisionManager,
    private val repo: ModelCatalogRepo,
) {
    fun authorizeDiscovery(id: String): Long = repo.authorizeDiscovery(label(id, 256))

    fun authorizeTrialSync(id: String): Long = repo.authorizeTrialSync(label(id, 256))

    fun validation(revision: Long, checks: List<RuntimeCatalog.EndpointCheck>) {
        revisions.tryChange(revision) { repo.applyEndpointChecks(checks) }
    }

    fun save(id: String, body: ObjectNode) {
        val revision = body.path("catalogRevision").takeIf { it.isIntegralNumber }?.longValue() ?: badInput("Missing probe catalog revision")
        val api = body.path("protocol").asString("")
        val at = runCatching { Instant.parse(body.path("probedAt").asString("")) }.getOrNull() ?: badInput("Invalid probe time")
        revisions.tryChange(revision) {
            // A probe run on old credentials, endpoint settings or compatibility rules cannot change today's routes.
            val (old, native) = repo.probeCapabilities(id, api) ?: missing()
            val latest = old.path(api)
            if (latest.has("at")) {
                val previous = latest.path("at").takeIf { it.isString }?.stringValue() ?: error("Invalid stored probe time")
                if (Instant.parse(previous) > at) return@tryChange false
            }
            val before = latest.path("values")
            val values = (before as? ObjectNode)?.deepCopy() ?: catalogJson.createObjectNode()
            if (native && body.path("cases").firstOrNull()?.path("status")?.asString("") == "pass") {
                for (check in body.path("cases")) {
                    // A test team's prepaid policy or a publication profile can reject before the supplier is contacted.
                    if (check.has("localProfile")) continue
                    val name = check.path("capability").asString("")
                    if (name in chatCapabilities && check.path("supported").isBoolean) values.put(name, check.path("supported").booleanValue())
                }
            }
            old.putObject(api).put("at", at.toString()).set("values", values)
            repo.writeProbe(id, old, at, body)
            before.properties().associate { it.key to it.value } != values.properties().associate { it.key to it.value }
        }
    }

    fun last(id: String): JsonNode {
        val row = repo.lastProbe(id) ?: missing()
        val report = catalogJson.readTree(row.first) as ObjectNode
        val saved = catalogJson.readTree(row.second)
        if (report.isEmpty && saved.isEmpty) return report
        report.set("appliedCompat", saved.takeUnless { it.isEmpty } ?: catalogJson.readTree("""{"stripFields":[],"rewriteRules":[]}"""))
        return report
    }
}
