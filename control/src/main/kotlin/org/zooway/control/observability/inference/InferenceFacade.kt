package org.zooway.control.observability.inference

import org.zooway.common.i18n.uiText
import org.zooway.control.config.CAPTURE_DISABLED_DETAIL
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.INFERENCE_CAPTURE_DISABLED
import org.zooway.control.config.InferenceRetention
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import org.zooway.control.observability.InferenceReadBudget
import org.zooway.control.observability.archive.TraceService
import org.zooway.control.observability.elastic.ElasticLogs
import org.zooway.control.observability.elastic.containsAcrossPieces
import org.zooway.control.observability.elastic.frameParts
import org.zooway.control.observability.elastic.matchingRequests
import org.zooway.control.observability.elastic.outboundReferences
import org.zooway.control.observability.elastic.requestsWithBody
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.observability.inference.model.INFERENCE_READ_BATCH
import org.zooway.control.observability.inference.model.LEGACY_SEARCH_BYTES
import org.zooway.control.observability.inference.model.LEGACY_SEARCH_EVENTS
import org.zooway.control.observability.inference.model.MAX_SEARCH_REQUESTS
import org.zooway.control.observability.inference.model.PortalDelivery
import org.zooway.control.observability.inference.model.inferenceStorageMinute
import org.zooway.control.observability.inference.model.inferenceStorageUntil
import org.zooway.control.observability.inference.model.searchTooBroad
import org.zooway.control.observability.inference.query.InferenceFrameQuery
import org.zooway.control.observability.inference.query.InferencePageQuery
import org.zooway.control.observability.inference.query.RequestPage
import org.zooway.control.observability.inference.query.RequestPageFilters
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

@Service
internal class InferenceFacade(
    private val pageQuery: InferencePageQuery,
    private val frames: InferenceFrameQuery,
    private val traces: TraceService,
    private val records: InferenceRecordService,
    history: InferenceRetention,
    private val external: ExternalObservability? = null,
) {
    private val retention = history.retention
    private val captureEnabled = history.enabled
    private val captureErrors = history.capture == "errors-only"
    private val keywordSearch = history.keywordSearch
    private val historyRetention = history.requestHistoryRetention

    fun requests(page: Int, size: Int, from: Instant?, to: Instant?, includeEvents: Boolean, params: Map<String, String>, verify: () -> Unit): RequestPage = InferenceReadBudget.list(pageQuery) {
        val result = this.page(page, size, from, to, params)
        val body = if (includeEvents) result.copy(events = traces.requestPageEvents(result.items.map { it["requestId"] as String })) else withRoutes(result)
        InferenceReadBudget.local(verify)
        body
    }

    fun ownRequests(user: UUID, team: UUID, page: Int, size: Int, from: Instant?, to: Instant?,
                    publicModel: String? = null, keyId: UUID? = null, outcome: String? = null,
                    verifySession: () -> Unit): RequestPage = InferenceReadBudget.list(pageQuery) {
        requirePortalAccess(team, user)
        val filters = mutableMapOf("teamId" to team.toString())
        publicModel?.trim()?.takeIf(String::isNotEmpty)?.let {
            if (it.length > 256 || it.any(Char::isISOControl)) badInput(uiText("inference.portalModel"))
            filters["publicModel"] = it
        }
        keyId?.let { filters["keyId"] = it.toString() }
        outcome?.trim()?.takeIf(String::isNotEmpty)?.let {
            if (it != "ok" && it != "error" && it != "unknown") badInput(uiText("inference.portalOutcome"))
            filters["outcome"] = it
        }
        val result = withRoutes(this.page(page, size, from, to, filters, user))
        requirePortalAccess(team, user)
        InferenceReadBudget.local(verifySession)
        result
    }

    private fun withRoutes(page: RequestPage): RequestPage {
        val ids = page.items.filter { (it["publicModel"] as? String).isNullOrBlank() }.map { it["requestId"] as String }
        val routes = traces.finishedRoutes(ids, pageQuery)
        if (routes.isEmpty()) return page
        return page.copy(items = page.items.map { row -> row + routes[row["requestId"] as String].orEmpty() })
    }

    fun ownRequest(user: UUID, team: UUID, requestId: String, after: String, limit: Int): Map<String, Any?> {
        requirePortalAccess(team, user)
        val attempt = finalAttempt(team, user, requestId)
        val page = records.page(requestId, after, limit, attempt)
        val detail = if (after != "0" || page["capture"] == "none") page else
            page + mapOf("api" to attempt.api, "publicModel" to attempt.publicModel) +
                traces.finishedRoutes(listOf(requestId), pageQuery)[requestId].orEmpty()
        requirePortalAccess(team, user)
        return detail
    }

    fun requirePortalAccess(team: UUID, user: UUID) = pageQuery.requirePortalAccess(team, user)

    fun finalAttempt(team: UUID, user: UUID, request: String): PortalDelivery {
        val oldest = if (captureEnabled && !captureErrors) cutoff() else Timestamp.from(Instant.now().minus(historyRetention))
        val (delivery, localBody) = pageQuery.finalAttempt(team, user, request, captureEnabled, oldest)
        if (captureEnabled && !captureErrors && !localBody && external?.archive?.requestsWithBody(listOf(request),oldest.toInstant())?.contains(request) != true) missing()
        return delivery
    }

    private fun cutoff() = Timestamp.from(Instant.now().minus(retention))

    fun page(page: Int, size: Int, from: Instant?, to: Instant?, filters: Map<String, String>, owner: UUID? = null): RequestPage {
        val keyword = filters["keyword"]?.takeIf(String::isNotBlank)
        val window = HistoryWindow.require(from, to, if (keyword == null) HistoryWindow.OBSERVATION_DAYS else HistoryWindow.KEYWORD_DAYS)
        if (page < 1 || size !in 1..100) badInput("Invalid request page")
        if (keyword != null) checkKeyword(keyword)
        if (owner != null && !captureEnabled) return RequestPage(emptyList(), 0, page, size,
            code = INFERENCE_CAPTURE_DISABLED, detail = CAPTURE_DISABLED_DETAIL)
        val auditSince = DeploymentTime.startOfDay(Instant.now(), 29)
        val bodySince = cutoff().toInstant()
        val oldest = if (owner == null) Instant.now().minus(historyRetention) else bodySince
        val first = maxOf(window.from, oldest)
        if (first >= window.to) return RequestPage(emptyList(), 0, page, size)
        val args = mutableMapOf<String, Any>("from" to HistoryWindow.sqlBound(first),
            "to" to window.toSql, "size" to size, "offset" to (page - 1L) * size)
        val conditions = RequestPageFilters(args, pageQuery.historyDays(first, window.to, args),
            filters, owner, captureEnabled, bodySince, auditSince, oldest)
        if (owner == null && keyword != null) matchKeyword(keyword, conditions, window)
        val where = conditions.where
        val bodyPresent = conditions.bodyPresent
        val rank = conditions.rank(filters)
        val archive = external?.archive
        val verify = { if (owner != null) requirePortalAccess(filters.getValue("teamId").let(UUID::fromString),owner) }
        if (bodyPresent != null && archive != null)
            return retainedPage(archive,page,size,args,where,rank,bodyPresent,bodySince,verify)
        if (bodyPresent != null) where += bodyPresent
        return pageQuery.local(page,size,args,where,rank,verify)
    }

    private fun retainedPage(target: ElasticLogs, page: Int, size: Int, args: Map<String,Any>, where: List<String>,
                             rank: String?, local: String, since: Instant, verify: () -> Unit): RequestPage {
        val result = linkedMapOf<String,Map<String,Any?>>()
        val offset = (page-1L)*size
        var total = 0L
        var cursor: Map<String,Any?>? = null
        do {
            val rows = pageQuery.batch(args,where,rank,local,cursor,verify)
            if (rows.isEmpty()) break
            cursor = rows.last()
            val absent = rows.filter { it["present"] != true }.map { it.getValue("requestId") as String }
            val retained = if (absent.isEmpty()) emptySet() else target.requestsWithBody(absent,since)
            for (row in rows) {
                val id = row.getValue("requestId") as String
                if ((row["present"] != true && id !in retained) || id in result) continue
                if (total++ >= offset && result.size < size) result[id] = row - "present" - "page_rank"
            }
        } while (rows.size == INFERENCE_READ_BATCH)
        val items = pageQuery.committedRead { pageQuery.withLedgerUsage(result.values.toList()) }
        return RequestPage(items,total,page,size)
    }

    private fun checkKeyword(word: String) {
        if (!captureEnabled) throw ControlProblem(HttpStatus.CONFLICT, INFERENCE_CAPTURE_DISABLED, "keyword", CAPTURE_DISABLED_DETAIL)
        if (!keywordSearch) throw ControlProblem(HttpStatus.CONFLICT, "INFERENCE_KEYWORD_SEARCH_DISABLED", "keyword",
            uiText("inference.disabled"))
        if (word.codePointCount(0,word.length) > 256) badInput("Search text exceeds 256 characters")
    }

    private fun matchKeyword(word: String, conditions: RequestPageFilters, window: HistoryWindow) {
        val where = conditions.where
        val args = conditions.args
        args["keyword"] = word
        val since = maxOf(window.from, cutoff().toInstant())
        if (since >= window.to) { where += "false"; return }
        args["bodySince"] = HistoryWindow.sqlBound(since)
        args["storageFrom"] = Timestamp.from(inferenceStorageMinute(since))
        args["storageTo"] = Timestamp.from(inferenceStorageUntil(window.to))
        val archive = external?.archive
        val matches = mutableSetOf<String>()
        if (archive != null) {
            val candidates = if (conditions.scoped) {
                val ids = pageQuery.keywordCandidates(where,args)
                if (ids.isEmpty()) { where += "false"; return }
                ids.takeIf { it.size <= MAX_SEARCH_REQUESTS }?.toSet()
            } else null
            matches.addAll(archive.matchingRequests(word,since,window.to,candidates))
            matches.addAll(archive.mixedKeywordMatches(frames,word,since,window.to,candidates?.minus(matches)))
        }
        referencedKeywordMatches(pageQuery, archive, records, word, since, window.to, where, args, matches)
        if (archive != null && matches.size > MAX_SEARCH_REQUESTS) searchTooBroad(uiText("inference.matches", MAX_SEARCH_REQUESTS))
        conditions.keyword(matches)
    }
}

/** Only a legacy PG locator or an incomplete local event can have the missing bytes in the other store. */
private fun ElasticLogs.mixedKeywordMatches(postgres: InferenceFrameQuery, word: String, from: Instant, to: Instant,
                                            requests: Set<String>? = null): Set<String> {
    if (word.isEmpty() || from >= to || requests?.isEmpty() == true) return emptySet()
    val partial = postgres.partial(from, to, requests)
    if (partial.size > LEGACY_SEARCH_EVENTS) searchTooBroad(uiText("inference.mixed"))
    val matches = mutableSetOf<String>()
    var remaining = LEGACY_SEARCH_BYTES
    for ((request,key) in partial) {
        if (request in matches) continue
        val keys = listOf(key)
        val local = InferenceReadBudget.local { postgres.parts(request,keys,false,from) }
        val remote = frameParts(request,keys,false,from)
        remaining -= (local + remote).sumOf { it.size }
        if (remaining < 0) searchTooBroad(uiText("inference.size"))
        if (containsAcrossPieces(InferenceReadBudget.local { postgres.parts(request,keys,true,from) },frameParts(request,keys,true,from),word)) matches += request
    }
    return matches
}

/** Authorize each batch of cross-store references locally before retrieving their bodies. */
private fun referencedKeywordMatches(pages: InferencePageQuery, archive: ElasticLogs?, bodies: InferenceRecordService,
                                     word: String, since: Instant, until: Instant, where: List<String>, args: Map<String,Any>,
                                     matches: MutableSet<String>) {
    val scope = where.joinToString(" AND ")
    val params = args + ("sourceSince" to HistoryWindow.sqlBound(bodies.captureSince()))
    val refs = pages.referencedBodies(scope, params, archive != null, matches, word, bodies::restoredOutboundContains)
    if (archive == null) return
    fun check(request: String, attempt: String) {
        if (request !in matches && bodies.referencedOutboundContains(request, attempt, word, bodies.captureSince())) matches += request
        if (matches.size > MAX_SEARCH_REQUESTS) searchTooBroad(uiText("inference.matches", MAX_SEARCH_REQUESTS))
    }
    for ((request, attempt) in refs) check(request, attempt)
    var inspected = refs.size
    for (candidates in archive.outboundReferences(since, until)) {
        val ids = candidates.map { it.first }.distinct().toTypedArray()
        val eligible = pages.eligibleReferences(scope, args, ids)
        for ((request,attempt) in candidates) {
            if (request !in eligible || request in matches || (request to attempt) in refs) continue
            if (++inspected > LEGACY_SEARCH_EVENTS) searchTooBroad(uiText("inference.unindexed"))
            check(request,attempt)
        }
    }
}
