package org.zooway.smoke

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.filter.Filter
import ch.qos.logback.core.spi.FilterReply
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

/** The smoke driver takes an exclusive OS lock before sending requests. The real billing writer
 * waits here before appending to its file; only releasing the lock lets the same append proceed.
 * A latch inside the JVM could not independently prove the write is stalled to the test process. */
class SlowBillingDiskFilter : Filter<ILoggingEvent>() {
    lateinit var gate: String

    override fun decide(event: ILoggingEvent): FilterReply {
        val file = Path.of(gate)
        if (!Files.exists(file)) return FilterReply.NEUTRAL
        FileChannel.open(file, READ).use { channel ->
            val available = channel.tryLock(0, 1, true)
            if (available != null) available.release()
            else {
                Files.writeString(file.resolveSibling("writer-waiting"), Thread.currentThread().name)
                channel.lock(0, 1, true).release()
            }
        }
        return FilterReply.NEUTRAL
    }
}
