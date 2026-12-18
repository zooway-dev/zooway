package org.zooway.gateway.customerrate

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.CustomerRates
import org.zooway.common.billing.RealtimeFunding
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.math.BigInteger

/** All three constraints must see the same final slot. This monitor covers local arithmetic only.
 * Independent Netty loops can otherwise both pass the team check or debit a Key after its team denied it. */
internal class CustomerRateWindow {
    private data class Meter(val scope: String, val limit: Long)
    private data class Hold(val scopes: List<String>,val estimate: Long,val bucket: Long,var actual: Long = -1)
    private val rpm = HashMap<String,Long>()
    private val tpm = HashMap<String,BigInteger>()
    @Volatile private var holds = java.util.concurrent.ConcurrentHashMap<String,Hold>()
    private val olderRounds = HashMap<String,Hold>()
    @Volatile private var view: CustomerRates.Snapshot? = null
    @Volatile private var expires = 0L

    fun valid() = view != null && System.nanoTime()<expires

    @Synchronized fun install(plan: CustomerRates.Snapshot,deadline: Long) {
        val last = view?.bucket ?: Long.MIN_VALUE
        if (plan.bucket<last) return
        if (plan.bucket>last) {
            rpm.clear()
            tpm.clear()
            // Realtime VAD may replay an already authorized round while the original session is still alive.
            olderRounds.entries.removeIf { it.value.bucket < plan.bucket-32 }
            // Only armed Realtime rounds can be replayed by the private callback after a window closes.
            holds = java.util.concurrent.ConcurrentHashMap()
        }
        view=plan
        expires=deadline
    }

    private fun scopes(c: AccessSnapshot.Client) = listOf(CustomerRates.key(c.keyId()),CustomerRates.member(c.teamId(),c.userId()),CustomerRates.team(c.teamId()))
    private fun meters(c: AccessSnapshot.Client, token: Boolean): List<Meter> {
        val expected=if(token) c.customerTpmScopes() else c.customerRpmScopes()
        return scopes(c).mapIndexedNotNull { index,scope ->
            val rule=view?.quotas?.get(scope)
            val cap=if(token) rule?.tpm else rule?.rpm
            when {
                cap!=null && cap>=0 -> Meter(scope,cap)
                // The auth snapshot can see a new Key/scope before the current immutable window has issued any share.
                (expected and (1 shl index))!=0 -> Meter(scope,0)
                else -> null
            }
        }
    }

    private fun hasGrant(c: AccessSnapshot.Client,plan: CustomerRates.Snapshot?,tokens: Boolean): Boolean {
        if (plan==null || plan.quotas.isEmpty()) return false
        return scopes(c).any { scope ->
            val quota=plan.quotas[scope]
            (if(tokens) quota?.tpm else quota?.rpm)?.let { it>=0 } == true
        }
    }

    fun hasTokenLimit(c: AccessSnapshot.Client): Boolean = c.customerTpmScopes() != 0 || hasGrant(c, view, true)

    fun hasRequestLimit(c: AccessSnapshot.Client): Boolean =
        c.customerRpmScopes() != 0 || c.rpmLimit() != null || hasGrant(c, view, false)

    fun request(c: AccessSnapshot.Client) {
        if (!hasRequestLimit(c)) return
        debitRequest(c)
    }

    @Synchronized private fun debitRequest(c: AccessSnapshot.Client) {
        val limits = meters(c,false)
        if (!valid()) {
            if (limits.isNotEmpty() || c.rpmLimit()!=null || c.customerRpmScopes()!=0) expired()
            return
        }
        if (limits.any { (rpm[it.scope] ?: 0)>=it.limit }) limited("Customer request rate limit reached")
        limits.forEach { rpm[it.scope]=(rpm[it.scope] ?: 0)+1 }
    }

    fun realtimeTokens(c: AccessSnapshot.Client, ids: List<String>) = tokens(c, ids) {
        if (view?.realtimeCallbackAvailable != true)
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Configure GATEWAY_RATE_CALLBACK_URL for Realtime token authorization")
        RealtimeFunding.MAX_INPUT + RealtimeFunding.MAX_OUTPUT
    }

    fun tokens(c: AccessSnapshot.Client,ids: List<String>,estimate: (Map<String,CustomerRates.Bound>) -> Long): Long {
        val plan=view
        val applicable=hasGrant(c,plan,true)
        if (!applicable && c.customerTpmScopes()==0) return -1
        val cost=if(applicable && valid()) estimate(plan!!.bounds) else -1
        return synchronized(this) {
            if(plan?.bucket!=view?.bucket) expired()
            debitTokens(c,ids,cost)
        }
    }

    private fun debitTokens(c: AccessSnapshot.Client,ids: List<String>,cost: Long): Long {
        val limits=meters(c,true)
        if (!valid()) {
            if (limits.isNotEmpty() || c.customerTpmScopes()!=0) expired()
            return -1
        }
        val bucket=view!!.bucket
        val existing=ids.mapNotNull { holds[it] ?: olderRounds[it] }
        if (existing.isNotEmpty() && existing.any { it.scopes!=scopes(c) }) throw ResponseStatusException(HttpStatus.CONFLICT,"Different token reservation owner")
        if (existing.size==ids.size) return existing.first().estimate
        if (limits.isEmpty()) return -1
        if (cost<0 && c.customerTpmScopes()!=0 && limits.any { it.limit==0L }) limited("Customer token limit reached")
        if (cost<0) return -1
        val missing=ids.filterNot { it in holds.keys || it in olderRounds }
        val total=cost.toBigInteger()*missing.size.toBigInteger()
        if (limits.any { (tpm[it.scope] ?: BigInteger.ZERO)+total>it.limit.toBigInteger() }) limited("Customer token limit reached")
        val accountScopes=scopes(c)
        for (id in missing) {
            val hold=Hold(accountScopes,cost,bucket)
            holds[id]=hold
            if (id.startsWith("rt-")) olderRounds[id]=hold
        }
        limits.forEach { tpm.merge(it.scope,total,BigInteger::add) }
        return cost
    }

    // Weakly consistent iteration takes no admission monitor. A newly inserted hold is picked up on the next poll.
    fun pending(): List<String> = holds.keys.toList()

    @Synchronized fun actual(values: Map<String,Long>) {
        for ((id,actual) in values) {
            val hold=holds[id] ?: continue
            if (hold.actual==actual) continue
            val change=(if(actual<0) hold.estimate else actual).toBigInteger() - (if(hold.actual<0) hold.estimate else hold.actual).toBigInteger()
            hold.actual=actual
            // A reply arriving after this bucket closed can reconcile the ledger but cannot refund the new bucket.
            if (hold.bucket==view?.bucket) hold.scopes.filter(tpm::containsKey).forEach { tpm.merge(it,change,BigInteger::add) }
        }
    }

    private fun limited(message: String): Nothing = throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,message)
    private fun expired(): Nothing = throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Customer rate allocation unavailable")
}
