package org.zooway.control.observability.store

// Two Control replicas can receive the same identity from different spools across midnight.
// A local unique index only covers one partition. Serialize the lookup and first insert for
// these IDs until the reporting transaction commits. Sorting also orders overlapping batches.
internal const val LOCK_REPORT_IDS = """SELECT pg_advisory_xact_lock(?::regclass::oid::int, lock_id)
        FROM (SELECT DISTINCT hashtext(id) AS lock_id FROM unnest(?::text[]) ids(id) ORDER BY lock_id) locks"""
