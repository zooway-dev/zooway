package org.zooway.control.config

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** JVMs inherit the deployment zone from the OS, TZ or -Duser.timezone. Store instants on the wire. */
internal object DeploymentTime {
    val zone: ZoneId get() = ZoneId.systemDefault()

    // Named regions share IANA rules. PostgreSQL uses the opposite sign in POSIX fixed-offset names.
    val postgresZone: String get() {
        val current = zone
        val offset = current.normalized() as? ZoneOffset ?: return current.id
        return if (offset == ZoneOffset.UTC) "UTC" else "UTC" + ZoneOffset.ofTotalSeconds(-offset.totalSeconds).id
    }

    fun startOfDay(now: Instant, daysBack: Long): Instant =
        now.atZone(zone).toLocalDate().minusDays(daysBack).atStartOfDay(zone).toInstant()
}
