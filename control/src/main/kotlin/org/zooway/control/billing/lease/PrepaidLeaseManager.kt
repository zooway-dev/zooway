package org.zooway.control.billing.lease

import org.zooway.common.billing.PrepaidLease
import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.billing.ledger.prepaidLeaseWeek
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.config.PrepaidLeaseSettings
import org.zooway.control.pricing.PrepaidChatQuote
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset.UTC
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

internal typealias LeaseQuote = (UUID, WalletReservation.Request, List<String>, Instant) -> PrepaidChatQuote
internal typealias LeaseDeadline = (Instant, Instant, UUID, String, List<String>) -> Instant

@Component
internal class PrepaidLeaseManager(
    private val tx: TransactionTemplate,
    private val teams: TeamRepo,
    private val wallets: WalletRepo,
    private val ledger: BillingLedgerRepo,
    private val settings: PrepaidLeaseSettings,
) {
    private enum class StrictReason { team_cap, pod_cap, low_balance, ineligible, week_boundary, repeat_closed }
    private val strictCounts = StrictReason.entries.associateWith { AtomicLong() }
    private val nextCapacityWarning = AtomicLong(System.nanoTime())
    private val log = LoggerFactory.getLogger(javaClass)
    private val repeatClosed = { strict(StrictReason.repeat_closed) }

    fun ineligible(): PrepaidLease.Grant = strict(StrictReason.ineligible)

    fun requestRecall(team: UUID): Boolean = wallets.requestRecall(team)

    fun metrics() = strictCounts.mapKeys { "prepaid_lease_strict_${it.key}_total" }.mapValues { it.value.get() }

    private fun strict(reason: StrictReason): PrepaidLease.Grant {
        strictCounts.getValue(reason).incrementAndGet()
        return PrepaidLease.Grant.strict(reason.name)
    }

    private fun capacityStrict(reason: StrictReason, team: UUID, holder: String, available: BigDecimal,
                               unit: BigDecimal, floor: BigDecimal, observed: Pair<Int,BigDecimal>? = null,
                               podUsed: BigDecimal? = null): PrepaidLease.Grant {
        val now = System.nanoTime()
        val next = nextCapacityWarning.get()
        if (now - next >= 0 && nextCapacityWarning.compareAndSet(next, now + TimeUnit.SECONDS.toNanos(1))) {
            // Early balance decisions only read outstanding blocks when this warning will be emitted.
            val (blocks, amount) = observed ?: wallets.leaseExposure(team, holder)
            log.warn("prepaid_lease_strict reason={} team={} available={} exposure={} blocks={} unit={} floor={} teamCap={} podUsed={} podCap={}",
                reason,team,available,amount,blocks,unit,floor,settings.teamCap,podUsed,settings.podCap)
        }
        return strict(reason)
    }

    fun acquire(id: UUID, input: WalletReservation.Request, team: UUID, holder: String, endpoints: List<String>,
                epoch: Long, command: PrepaidLease.Acquire, quote: LeaseQuote, deadline: LeaseDeadline): PrepaidLease.Grant? =
        tx.execute {
            wallets.checkLeaseSlot(holder, epoch, command.slotFence())
            issue(id, input, team, holder, endpoints, epoch, quote, deadline)
        }

    private fun issue(id: UUID, input: WalletReservation.Request, team: UUID, holder: String,
                      endpoints: List<String>, epoch: Long, quoteFor: LeaseQuote, deadline: LeaseDeadline): PrepaidLease.Grant? {
        wallets.lockLeaseQuotation()
        val currency = teams.lockLeaseCurrency(input, team) ?: return strict(StrictReason.ineligible)
        // Only if the operator enables a machine-wide fuse do different teams on this holder share a lock.
        // Otherwise both the exposure calculation and the cash mutation serialize on this team's wallet.
        val now = wallets.leaseTime(holder, currency, settings.podCap.signum() > 0)
        val week = now.atZone(UTC).toLocalDate().with(DayOfWeek.MONDAY)
        val born = GatewayRequestId.createdAt(input.requestId()) ?: return strict(StrictReason.ineligible)
        // A lost Sunday grant cannot be issued again in Monday's partition, even for a freshly arrived request.
        if (prepaidLeaseWeek(id) != week || born.atZone(UTC).toLocalDate().with(DayOfWeek.MONDAY) != week)
            return strict(StrictReason.week_boundary)
        ledger.lockLeaseWeek(week)
        val available = wallets.lockLeaseBalance(team)
        val requested = input.requestedMaxOutputTokens() ?: -1L
        val repeat = wallets.replayLease(id, week, holder, epoch, team, input, endpoints, requested, now, repeatClosed)
        if (repeat != null) return repeat
        val quote = quoteFor(team, input, endpoints, now)
        if (currency != quote.currency) return strict(StrictReason.ineligible)
        val unit = quote.amount
        if (unit.signum() <= 0) return strict(StrictReason.ineligible)
        // Leave a strict single-call balance available, including when the next cold Pod cannot rent a block.
        val floor = unit * settings.minRequests.toBigDecimal()
        if (unit > settings.teamCap) return capacityStrict(StrictReason.team_cap,team,holder,available,unit,floor)
        if (available < unit && requestRecall(team)) return null
        if (available - unit < floor) return capacityStrict(StrictReason.low_balance,team,holder,available,unit,floor)
        val exposure = wallets.leaseExposure(team, holder)
        val count = minOf(settings.maxRequests.toLong(), settings.initialRequests.toLong() shl minOf(16,exposure.first))
        val teamRemaining = settings.teamCap - exposure.second
        var amount = minOf(unit * count.toBigDecimal(), available - unit, teamRemaining)
        if (settings.podCap.signum() > 0) {
            val used = wallets.podExposure(holder, currency)
            val remaining = settings.podCap - used
            if (remaining < floor && remaining < teamRemaining)
                return capacityStrict(StrictReason.pod_cap,team,holder,available,unit,floor,exposure,used)
            amount = minOf(amount,remaining)
        }
        amount = amount.divideToIntegralValue(unit) * unit
        if (amount < floor) return capacityStrict(StrictReason.team_cap,team,holder,available,unit,floor,exposure)
        val until = deadline(now, minOf(now.plus(settings.ttl), week.plusWeeks(1).atStartOfDay(UTC).toInstant()),team,input.publicModel(),endpoints)
        wallets.storeLease(id, team, holder, week, currency, input, endpoints, requested, quote, amount, now, until, settings.grace, epoch)
        return PrepaidLease.Grant("leased",id,currency,amount,unit,quote.maxOutputTokens,until,now)
    }
}
