package org.zooway.common.observability

import org.zooway.common.id.UuidV7
import java.time.Instant
import java.util.UUID

/** RFC 9562 UUIDv7, with 48 bits of Unix time in milliseconds and 74 random bits. */
object GatewayRequestId {
    fun create(at: Instant): String = createUuid(at).toString()

    fun createUuid(at: Instant): UUID = UuidV7.create(at.toEpochMilli())

    fun createdAt(id: String): Instant? {
        if (id.length != 36 || id[14] != '7') return null
        val uuid = try { UUID.fromString(id) } catch (_: IllegalArgumentException) { return null }
        return if (uuid.toString() == id) createdAt(uuid) else null
    }

    fun createdAt(id: UUID): Instant? = if (id.version() == 7 && id.variant() == 2)
        Instant.ofEpochMilli(id.mostSignificantBits ushr 16) else null
}
