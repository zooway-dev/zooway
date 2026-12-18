package org.zooway.control.commerce

import org.zooway.control.db.ControlListPage
import org.zooway.control.db.controlRow
import org.zooway.control.db.listPage
import org.zooway.control.http.badInput
import org.zooway.control.http.forbidden
import org.zooway.control.http.missing
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

private const val ORDER_COLUMNS = "id AS order_id,team_id,payer_id,offer_id,channel,creem_product_id,creem_test_mode,nullif(provider_paid_minor,-1)::text AS provider_paid_minor,nullif(provider_tax_minor,-1)::text AS provider_tax_minor,currency,amount,bonus_amount,status,provider_trade_no,create_time,expires_at,nullif(paid_at,timestamptz 'epoch') AS paid_at"

@Component
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
internal class RechargeQuery(private val db:JdbcTemplate) {
    private fun requireMember(user:UUID,team:UUID) {
        if (db.queryForObject("""SELECT EXISTS(SELECT FROM account_member m JOIN account_user u ON u.id=m.user_id
                JOIN account_team t ON t.id=m.team_id WHERE m.user_id=? AND m.team_id=? AND m.portal_access
                AND NOT m.deleted AND u.status='active' AND NOT u.deleted AND NOT t.deleted)""",Boolean::class.java,user,team)!=true)
            forbidden("需要该团队的有效门户成员资格。")
    }

    fun page(user:UUID?,team:UUID?,status:String?,channel:String?,number:Int,size:Int):Map<String,Any> {
        val page = ControlListPage(number,size)
        if (user!=null) requireMember(user,team ?: badInput("请指定 teamId。"))
        if (page.offset>10000) badInput("翻页超过上限，请缩小查询范围。")
        if (status!=null && status !in setOf("pending","paid","expired","failed")) badInput("未知订单状态。")
        if (channel!=null && channel !in setOf("epay","stripe","creem")) badInput("未知支付渠道。")
        val args=mutableListOf<Any>()
        val clause=buildString {
            append(" FROM recharge_order WHERE NOT deleted")
            if (team!=null) { append(" AND team_id=?"); args.add(team) }
            if (status!=null) { append(" AND status=?"); args.add(status) }
            if (channel!=null) { append(" AND channel=?"); args.add(channel) }
        }
        return db.listPage(page,"SELECT count(*)"+clause,"SELECT "+ORDER_COLUMNS+clause+" ORDER BY create_time DESC,id DESC",args)
    }

    fun one(user:UUID?,order:UUID):Map<String,Any?> {
        val row = db.queryForList("SELECT "+ORDER_COLUMNS+" FROM recharge_order WHERE id=? AND NOT deleted",order).singleOrNull() ?: missing()
        if (user!=null) requireMember(user,row["team_id"] as UUID)
        return controlRow(row)
    }
}
