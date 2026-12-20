package org.zooway.control.referral

import org.zooway.common.i18n.uiText
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.listPage
import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Component
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
internal class ReferralQuery(private val db: JdbcTemplate) {
    fun center(user:UUID, number:Int, size:Int): Map<String,Any> {
        val code = db.queryForObject("SELECT code FROM referral_profile WHERE user_id=? AND NOT deleted",String::class.java,user)!!
        val count = db.queryForObject("SELECT count(*) FROM referral_profile WHERE inviter_id=? AND NOT deleted",Long::class.java,user)!!
        val totals = db.queryForList("SELECT currency,credited AS amount FROM referral_earnings WHERE inviter_id=? AND NOT deleted ORDER BY currency",user)
        return mapOf("inviteCode" to code,"invitedCount" to count,"creditedByCurrency" to totals,"records" to records(user,number,size))
    }

    fun records(inviter:UUID?,number:Int,size:Int):Map<String,Any> {
        val page = ControlListPage(number,size)
        if (page.offset>10000) badInput(uiText("recharge.page"))
        val clause=" FROM referral_reward WHERE NOT deleted"+if(inviter==null) "" else " AND inviter_id=?"
        val fields="SELECT order_id,inviter_id,invitee_id,team_id,currency,amount,status,reason,create_time"
        return db.listPage(page,"SELECT count(*)"+clause,fields+clause+" ORDER BY create_time DESC,order_id DESC",listOfNotNull(inviter))
    }
}
