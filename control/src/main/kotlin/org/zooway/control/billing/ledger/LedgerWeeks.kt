package org.zooway.control.billing.ledger

import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.http.badInput
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.util.UUID

internal fun Instant.utcWeek(): LocalDate = atZone(UTC).toLocalDate().with(java.time.DayOfWeek.MONDAY)

internal fun prepaidLeaseWeek(id: UUID): LocalDate = GatewayRequestId.createdAt(id)?.utcWeek()
    ?: badInput("A prepaid lease ID must be a UUIDv7")

internal data class OpenedBillingRequest(val week: LocalDate, val created: Boolean)

internal data class OpenChatRow(val week: LocalDate, val firstSeen: Instant)
