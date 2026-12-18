package org.zooway.control.publishing.redemption

import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.publishing.publishingPage
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Component
internal class RedemptionQuery(private val db: JdbcTemplate) {
    private val state = """CASE WHEN c.redeemed_at<>TIMESTAMPTZ 'epoch' THEN 'redeemed' WHEN c.revoked_at<>TIMESTAMPTZ 'epoch' THEN 'revoked'
        WHEN c.expires_at<>TIMESTAMPTZ 'epoch' AND c.expires_at<=statement_timestamp() THEN 'expired' ELSE 'unused' END"""

    private val fields = """c.code,c.label,c.amount,c.currency,$state AS status,c.expires_at AS "expiresAt",
        c.redeemed_team AS "redeemedTeamId",c.redeemed_user AS "redeemedUserId",coalesce(t.name,'') AS "redeemedTeam",
        c.redeemed_at AS "redeemedAt",c.create_time AS "createdAt" """

    private val from = "FROM redemption_code c LEFT JOIN account_team t ON t.id=c.redeemed_team WHERE NOT c.deleted"

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(status: String?, q: String?, page: Int, size: Int): Map<String, Any> {
        val terms = mutableListOf<String>()
        val args = mutableListOf<Any>()
        if (status != null && status != "all") {
            if (status !in setOf("unused","redeemed","revoked","expired")) badInput("Unknown redemption status")
            terms += "$state=?"
            args += status
        }
        if (!q.isNullOrBlank()) {
            terms += "strpos(lower(concat_ws(' ', c.code,c.label,t.name)),lower(?))>0"
            args += label(q, 256)
        }
        val filter = terms.joinToString("") { " AND $it" }
        val items = db.publishingPage(page, size, fields, from + filter, "c.create_time DESC,c.id", *args.toTypedArray())
        val summary = db.queryForList("""SELECT currency,status,count(*) AS count,sum(amount) AS amount
            FROM (SELECT currency,amount,$state AS status FROM redemption_code c WHERE NOT deleted) all_codes
            GROUP BY currency,status ORDER BY currency,status""")
        return mapOf("items" to items.items, "total" to items.total, "page" to page, "size" to size, "summary" to summary)
    }

    fun issued(ids: Array<UUID>): List<Map<String, Any?>> =
        db.queryForList("SELECT $fields $from AND c.id=ANY(?::uuid[]) ORDER BY c.create_time DESC,c.id", ids)

    fun exists(key: String) =
        db.queryForObject("SELECT EXISTS(SELECT FROM redemption_code WHERE code=? AND NOT deleted)", Boolean::class.java, key) == true

    fun redeemed(key: String, team: UUID): Map<String, Any?>? =
        db.queryForList("""SELECT label,amount,currency FROM redemption_code WHERE code=?
            AND redeemed_team=? AND NOT deleted""", key, team).singleOrNull()
}
