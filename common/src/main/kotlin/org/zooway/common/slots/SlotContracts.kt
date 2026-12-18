package org.zooway.common.slots

import java.nio.file.Path
import java.util.UUID

/** Wire identity is URL safe. Writer, recovery and late-audit grants cannot substitute for each other. */
data class SlotPool(val scope: String, val role: String) {
    init {
        require(scope.length in 1..40 && scope.all { it in 'a'..'z' || it in '0'..'9' || it == '-' })
        require(role == "gateway" || role == "protocol")
    }
}

data class SlotBoot(val pool: SlotPool, val boot: UUID, val podUid: String) {
    init { require(podUid.length in 1..128 && podUid.none(Char::isISOControl)) }
}

data class SlotGrant(val pool: SlotPool, val slot: Int, val epoch: Long, val boot: UUID,
                     val kind: String, val generation: Long, val podUid: String,
                     val ttlMs: Long, val tailReady: Boolean = false, val manifest: List<SlotFile> = emptyList(), val directoryRequired: Boolean = false,
                     val purge: Boolean = false, val archiveRetentionMs: Long = java.time.Duration.ofDays(14).toMillis()) {
    init {
        require(slot in 0..1023 && epoch > 0 && kind in setOf("writer","recovery","audit"))
        require(if (kind == "writer") generation == 0L else generation > 0)
    }
    fun holder() = "nfs.${pool.scope}.${pool.role}.$slot"
    fun instance() = "${holder()}.$epoch"
    fun fence() = "$kind:$generation:$boot"
    fun directory(root: Path): Path = root.resolve(pool.role).resolve("slot-$slot").resolve("epoch-$epoch")
    companion object {
        const val HEADER = "X-Report-Slot"
        fun parse(instance: String, fence: String?): SlotGrant? = runCatching {
            val (prefix, scope, role, slot, epoch) = instance.split('.').also { require(it.size == 5) }
            val (kind, generation, boot) = requireNotNull(fence).split(':').also { require(it.size == 3) }
            SlotGrant(SlotPool(scope,role),slot.toInt(),epoch.toLong(),UUID.fromString(boot),kind,generation.toLong(),"",0)
                .also { require(prefix == "nfs" && it.instance() == instance && it.fence() == fence) }
        }.getOrNull()
    }
}

/** hash identifies the complete visible prefix, including any unterminated suffix. */
data class SlotFile(val name: String, val segment: String, val length: Long, val complete: Long, val sha256: String, val retainUntilMs: Long = Long.MAX_VALUE) {
    init {
        val parts = name.split('.')
        val stem = parts.first()
        require(stem == "billing" || (0..15).any { stem == "billing-$it" })
        require(parts.last() == "jsonl" && (parts.size == 2 || parts.size == 3 &&
            (parts[1].toIntOrNull()?.let { it > 0 && it.toString() == parts[1] } == true ||
                runCatching { UUID.fromString(parts[1]).toString() == parts[1] }.getOrDefault(false))))
        require(complete in 0..length && (if (complete == 0L) segment.isEmpty() else digest(segment)) && digest(sha256))
    }
    private fun digest(s: String) = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }
}

data class SlotManifest(val grant: SlotGrant, val files: List<SlotFile>, val terminatedPodUid: String = "", val directoryClean: Boolean = false)
/** Implementations must positively confirm termination of this exact Kubernetes UID. */
fun interface PodTerminationProbe { fun terminated(podUid: String): Boolean }
