package org.zooway.control.catalog.runtime

import org.zooway.control.accounts.auth.ACTIVE_CATALOG_OPERATOR
import org.zooway.control.accounts.auth.PORTAL_MEMBERS
import org.zooway.control.catalog.CatalogLabels
import org.zooway.control.catalog.catalogRead
import org.zooway.control.catalog.catalogRow
import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.catalog.publication.ModelFilter
import org.zooway.control.catalog.publication.ProtocolSupport
import org.zooway.control.catalog.teamBatchEndpoints
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

// A month follows its dated releases. The suffix is a sort key, never a date to parse.
private const val BY_RELEASE = """CASE
    WHEN m.release_date > DATE '1970-01-01' THEN to_char(m.release_date, 'YYYY-MM-DD')
    WHEN m.release_month <> '' THEN m.release_month || '-00'
    ELSE '' END DESC, p.public_model ASC"""

// A model with several tags takes the highest promotion without duplicating its publication.
private const val PROMOTION_TIER = """COALESCE((SELECT min(CASE lower(tag)
    WHEN 'recommended' THEN 0 WHEN 'featured' THEN 0 WHEN 'hot' THEN 1 WHEN 'new' THEN 2 END)
    FROM unnest(m.tags) AS labels(tag)), 3)"""

@Service
internal class ModelDirectoryQuery(private val db: JdbcTemplate, transactions: TransactionTemplate) {
    private val snapshot = catalogRead(transactions)

    /** Visibility, facets, eligible endpoints and viewer-specific prices must reflect the same publication. */
    fun <T : Any> consistent(block: ModelDirectoryQuery.() -> T): T = snapshot.execute { block() }

    class Scope(val from: String, val args: List<Any>, val labels: CatalogLabels = CatalogLabels(),
                val keyword: Boolean = false) {
        val vendorName = labels.vendor("v.id", "v.name")
    }

    fun count(scope: Scope): Long {
        val sql = "SELECT count(*) " + scope.from
        if (!scope.keyword) return db.queryForObject(sql, Long::class.java, *scope.args.toTypedArray())!!
        return db.queryForObject(scope.labels.prefix + sql, Long::class.java, *(scope.labels.args + scope.args).toTypedArray())!!
    }

    fun visible(user: UUID?, team: UUID?, exactName: String? = null, byPublication: Boolean = false): Scope {
        val conditions = mutableListOf("EXISTS (SELECT FROM $AVAILABLE_ENDPOINTS e WHERE e.public_model=p.public_model)")
        val args = mutableListOf<Any>()
        if (team == null) {
            if (user == null) {
                conditions += "p.guest_visible"
            } else {
                conditions += "(p.guest_visible OR EXISTS ($ACTIVE_CATALOG_OPERATOR AND o.user_id=?))"
                args += user
            }
        } else {
            if (db.queryForObject("""SELECT EXISTS (SELECT FROM $PORTAL_MEMBERS m JOIN account_team t ON t.id=m.team_id
                    JOIN account_user u ON u.id=m.user_id AND u.status='active' AND NOT u.deleted
                    WHERE m.team_id=? AND m.user_id=? AND NOT m.deleted AND NOT t.deleted)""",
                    Boolean::class.java, team, user) != true) throw ResponseStatusException(HttpStatus.FORBIDDEN)
            conditions += "EXISTS (SELECT FROM $EFFECTIVE_TEAM_MODELS a WHERE a.model=p.public_model AND a.team_id=?)"
            args += team
        }
        // Only visible publications participate in ranking and alias search. A direct detail
        // lookup keeps its own routes and prices, even when another name wins the list card.
        val selection = when {
            exactName != null -> { args += exactName; "p.public_model=?" }
            // Team selectors need the actual protocol set for each independently authorised name.
            team != null && byPublication -> "TRUE"
            else -> "p.card_rank=1"
        }
        return Scope("""FROM (
                SELECT p.model_id,p.public_model,p.guest_visible,p.guest_price_mode,
                    row_number() OVER (PARTITION BY p.model_id ORDER BY (p.public_model=p.model_id) DESC,
                        p.guest_visible DESC,p.public_model) AS card_rank,
                    array_agg(p.public_model) OVER siblings AS names,
                    array_agg(p.guest_visible) OVER siblings AS visibility
                FROM catalog_publication p WHERE ${conditions.joinToString(" AND ")}
                WINDOW siblings AS (PARTITION BY p.model_id ORDER BY p.public_model
                    ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING)
            ) p JOIN catalog_model m ON m.id=p.model_id
            JOIN catalog_vendor v ON v.id=m.vendor_id WHERE $selection""", args)
    }

    fun narrow(visible: Scope, filter: ModelFilter, except: String = ""): Scope {
        val conditions = mutableListOf<String>()
        val args = visible.args.toMutableList()
        fun add(condition: String, value: String?) {
            if (value != null) {
                conditions += condition
                args += label(value, 256)
            }
        }
        fun multiple(condition: String, values: List<String>, normalized: Boolean = true) {
            if (values.size > 100) badInput("Too many facet values")
            if (values.isEmpty()) return
            conditions += condition
            args.add(values.map { label(it, 256).let { name -> if (normalized) name.lowercase() else name } }.distinct().toTypedArray())
        }
        if (except != "vendors") multiple("v.id=ANY(?::text[])", filter.vendorIds + listOfNotNull(filter.vendorId), false)
        if (except != "categories") add("m.category=lower(?)", filter.category)
        add("m.lifecycle=lower(?)", filter.lifecycle)
        if (except != "modalities") multiple("m.input_modalities @> ?::text[]", filter.modalities + listOfNotNull(filter.inputModality))
        add("lower(?)=ANY(m.output_modalities)", filter.outputModality)
        if (except != "capabilities") multiple("m.capabilities @> ?::text[]", filter.capabilities + listOfNotNull(filter.capability))
        if (except != "protocols") multiple("""EXISTS (SELECT FROM $AVAILABLE_ENDPOINTS e
            WHERE e.public_model=p.public_model AND e.protocols && ?::text[])""", filter.protocols)
        filter.minContext?.let { conditions += "m.context_window>=?"; args += it }
        add("lower(?)=ANY(m.tags)", filter.tag)
        val keyword = filter.q?.takeIf(String::isNotBlank)
        add("""strpos(lower(concat_ws(' ',array_to_string(p.names,' '),${visible.labels.displayName},m.model_code,
                ${visible.vendorName},${visible.labels.description},array_to_string(m.tags,' '))),lower(?))>0""", keyword)
        val where = if (conditions.isEmpty()) "" else conditions.joinToString(" AND ", prefix=" AND ")
        return Scope(visible.from + where, args, visible.labels, keyword != null)
    }

    fun facets(visible: Scope, filter: ModelFilter): Map<String, Any> {
        val groups = mapOf("vendors" to "v.id", "categories" to "m.category", "capabilities" to "unnest(m.capabilities)",
            "modalities" to "unnest(m.input_modalities)", "protocols" to """unnest(ARRAY(SELECT DISTINCT api
                 FROM $AVAILABLE_ENDPOINTS e,unnest(e.protocols) api WHERE e.public_model=p.public_model))""")
        val params = mutableListOf<Any>().apply { addAll(visible.labels.args) }
        val queries = groups.map { (kind, field) ->
            val scope = narrow(visible, filter, kind)
            params.addAll(scope.args)
            val name = if (kind == "vendors") visible.vendorName else "NULL::text"
            "SELECT '$kind' AS kind,$field AS id,$name AS name,count(*) AS n ${scope.from} GROUP BY 2,3"
        }
        val sql = visible.labels.prefix + queries.joinToString(" UNION ALL ") + " ORDER BY 1,2"
        val rows = db.queryForList(sql, *params.toTypedArray()).groupBy { it["kind"] }
        val total = count(visible)
        return groups.keys.associateWith { kind ->
            if (kind == "vendors") rows[kind].orEmpty().map { mapOf("id" to it["id"], "name" to it["name"], "count" to it["n"]) }
            else rows[kind].orEmpty().associate { it["id"] to it["n"] }
        } + ("totalVisible" to total)
    }

    class Cards(
        val rows: List<Map<String, Any?>>,
        val onlineEndpoints: Map<String, List<String>>,
        val batchEndpoints: Map<String, List<String>>,
        val protocolSupport: Map<String, List<ProtocolSupport>>,
        val quotedAt: Instant,
    )

    fun cards(scope: Scope, team: UUID?, limit: Int?, offset: Long, sort: String = "recommended"): Cards? {
        val order = when (sort) {
            "recommended" -> "$PROMOTION_TIER, $BY_RELEASE"
            "newest" -> BY_RELEASE
            "context_desc" -> "m.context_window DESC NULLS LAST,p.public_model"
            else -> "p.public_model"
        }
        val args = scope.labels.args + scope.args + if (limit == null) emptyList() else listOf(limit, offset)
        val rows = db.query(scope.labels.prefix + """SELECT p.public_model AS "publicModel", v.id AS "vendorId", ${scope.vendorName} AS "vendorName",
            nullif(v.logo_url,'') AS "vendorLogo", p.guest_visible AS "guestVisible",
            p.guest_price_mode AS "guestMode", p.names, p.visibility, ${scope.labels.cardColumns},
            ARRAY(SELECT DISTINCT api FROM $AVAILABLE_ENDPOINTS e CROSS JOIN LATERAL unnest(e.protocols) a(api)
                  WHERE e.public_model=p.public_model ORDER BY api) AS protocols """ +
            scope.from + " ORDER BY $order" + if (limit == null) "" else " LIMIT ? OFFSET ?",
            { r, _ -> catalogRow(r) }, *args.toTypedArray())
        if (rows.isEmpty()) return null
        val ids = rows.map { it.getValue("publicModel") as String }.toTypedArray()
        val protocolSupport = db.protocolSupport(ids)
        val online = mutableMapOf<String, MutableList<String>>()
        val batch = mutableMapOf<String, MutableList<String>>()
        // Scope the grant to the published name as well as the endpoint. A mixed endpoint can quote both.
        val batchAccess = if (team == null) "" else
            "AND endpoint_id IN (${teamBatchEndpoints("?", "available.public_model")})"
        db.query("""SELECT public_model,endpoint_id,'openai-batch'<>ANY(protocols) AS online,
            'openai-batch'=ANY(protocols) $batchAccess AS batch FROM $AVAILABLE_ENDPOINTS available
            WHERE public_model=ANY(?::text[])""" + (if (team == null) " AND public_quote" else "") + " ORDER BY endpoint_id",
            RowCallbackHandler { row ->
                val model = row.getString("public_model")
                val endpoint = row.getString("endpoint_id")
                if (row.getBoolean("online")) online.getOrPut(model) { mutableListOf() }.add(endpoint)
                if (row.getBoolean("batch")) batch.getOrPut(model) { mutableListOf() }.add(endpoint)
            }, *listOfNotNull(team, ids).toTypedArray())
        val at = db.queryForObject("SELECT CURRENT_TIMESTAMP", Timestamp::class.java)!!.toInstant()
        return Cards(rows, online, batch, protocolSupport, at)
    }
}
