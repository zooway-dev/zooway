package org.zooway.control.referral

import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class ReferralService(private val referrals:ReferralRepo,private val query:ReferralQuery,
                               private val manager: ReferralManager) {
    fun center(user:UUID,page:Int,size:Int):Map<String,Any> {
        referrals.ensure(user)
        return query.center(user,page,size)
    }
    fun policy() = manager.policy()
    fun update(input:ReferralUpdate) = manager.save(input)
}
