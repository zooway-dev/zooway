package org.zooway.control.observability

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.time.Instant
import java.util.Base64
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** Both stores compare the original event time at PostgreSQL's microsecond precision. */
internal fun Instant.epochMicros(): Long = Math.addExact(Math.multiplyExact(epochSecond, 1_000_000L), nano / 1_000L)
internal fun instantFromMicros(value: Long): Instant = Instant.ofEpochSecond(
    Math.floorDiv(value, 1_000_000L), Math.floorMod(value, 1_000_000L) * 1_000L)

internal data class ObservationCursor(val micros: Long, val index: Long, val identity: String, val kind: String) :
    Comparable<ObservationCursor> {
    override fun compareTo(other: ObservationCursor): Int =
        compareValuesBy(this, other, { it.micros }, { it.index }, { it.identity }, { it.kind })

    fun token(): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { it.writeLong(micros); it.writeLong(index); it.writeUTF(identity); it.writeUTF(kind) }
        return "t1." + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray())
    }

    companion object {
        fun read(token: String, resolveOld: (Long) -> ObservationCursor?): ObservationCursor? {
            if (token == "0") return null
            fun invalid(): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid observation cursor")
            if (token.length > 2048) invalid()
            if (!token.startsWith("t1.")) return token.toLongOrNull()?.takeIf { it > 0 }?.let(resolveOld) ?: invalid()
            return try {
                val input = DataInputStream(ByteArrayInputStream(Base64.getUrlDecoder().decode(token.substring(3))))
                val key = ObservationCursor(input.readLong(), input.readLong(), input.readUTF(), input.readUTF())
                if (input.available() != 0 || key.index < 0) invalid()
                key
            } catch (_: java.io.IOException) { invalid() } catch (_: IllegalArgumentException) { invalid() }
        }
    }
}
