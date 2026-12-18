package org.zooway.control.storage

import org.zooway.control.PostgresFixture
import org.zooway.control.billing.ledger.BillingLedgerRepo
import org.zooway.control.config.BillingEvidenceRetention
import org.zooway.control.config.InferenceRetention
import org.zooway.control.maintenance.DayStorageRepo
import org.zooway.control.maintenance.LedgerPartitionRepo
import java.time.Duration

internal fun PostgresFixture.weekStorage() =
    LedgerStorageManager(BillingLedgerRepo(db), LedgerPartitionRepo(db), tx, mapper)

internal fun PostgresFixture.postgresStorage() =
    PostgresStorageService(weekStorage(), LedgerStorageQuery(db, mapper),
        DayStorageManager(DayStorageRepo(db), tx, BillingEvidenceRetention(Duration.ofDays(3)),
            InferenceRetention(Duration.ofDays(30))))
