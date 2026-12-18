package org.zooway.control.slots

import org.zooway.control.http.ControlProblem
import org.springframework.http.HttpStatus

internal fun slotRejected(): Nothing = throw ControlProblem(HttpStatus.FORBIDDEN,"SLOT_FENCED","slot","Slot authority expired or changed")

/** Only these canonical identifiers belong to PG slots. Existing local instance names may also begin with nfs. */
internal fun slotHolder(name: String): Boolean {
    if (!name.startsWith("nfs.")) return false
    val parts = name.split('.')
    if (parts.size != 4) return false
    val id = parts.last().toIntOrNull() ?: return false
    return id in 0..1023 && id.toString() == parts.last() &&
        runCatching { org.zooway.common.slots.SlotPool(parts[1],parts[2]) }.isSuccess
}

internal fun slotSource(name: String): Boolean {
    if (!name.startsWith("nfs.")) return false
    val epoch = name.substringAfterLast('.')
    val n = epoch.toLongOrNull() ?: return false
    return n > 0 && n.toString() == epoch && slotHolder(name.substringBeforeLast('.'))
}
