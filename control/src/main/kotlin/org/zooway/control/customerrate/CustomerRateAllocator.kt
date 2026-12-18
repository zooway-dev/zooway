package org.zooway.control.customerrate

import org.zooway.common.access.CustomerRates
import org.zooway.common.access.CustomerRates.Bound
import org.zooway.common.access.CustomerRates.Limits
import org.zooway.common.access.IpNetwork
import org.zooway.control.http.badInput
import java.net.URI

internal data class RateEpoch(val grants: Map<String, Limits>, val bounds: Map<String, Bound>)

internal object CustomerRateAllocator {
    fun callbackOrigin(pod: CustomerRates.Heartbeat, directPeer: String?): String {
        if (pod.callbackUrl.isEmpty()) {
            if (pod.listenerPort !in 1..65535) badInput("Missing Gateway listener port")
            // A proxy can still carry ordinary rate windows. Only a TPM-metered voice session needs the return route.
            if (directPeer == null || IpNetwork.literal(directPeer) == null) return ""
            return URI(if (pod.tls) "https" else "http", null, directPeer, pod.listenerPort, null, null, null).toASCIIString()
        }
        val uri = pod.callbackUrl.takeIf { it.length <= 1024 }?.let { runCatching { URI(it) }.getOrNull() }
        if (uri == null || uri.scheme !in setOf("http", "https") || uri.host == null || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in setOf("", "/") || uri.port !in -1..65535 ||
            uri.port == 0 || uri.rawAuthority.endsWith(':') || IpNetwork.literal(uri.host.removeSurrounding("[", "]"))?.all { it == 0.toByte() } == true)
            badInput("GATEWAY_RATE_CALLBACK_URL must be the HTTP(S) origin of this Gateway instance")
        return uri.toASCIIString().removeSuffix("/")
    }

    /** Distribute the remainder across six fixed slots. Reducing a limit never reissues a previous slot. */
    fun allowance(limit: Long, bucket: Long, previous: List<Long>): Long {
        if (limit < 0) return -1
        val phase = Math.floorMod(bucket,6).toLong()
        val rem = limit % 6
        val allocated = limit/6 + ((phase+1)*rem+5)/6 - (phase*rem+5)/6
        val left = previous.fold(limit) { available, used -> (available-used.coerceIn(0,available)).coerceAtLeast(0) }
        return minOf(allocated,left)
    }

    fun share(total: Long, size: Int, index: Int, bucket: Long): Long {
        if (total<0) return -1
        if (size==0 || index<0) return 0
        val rotation = Math.floorMod(bucket/6+bucket%6,size)
        val offset = Math.floorMod(index-rotation,size)
        return total/size + if (offset < total%size) 1 else 0
    }
}
