package org.zooway.gateway.access

import org.zooway.common.access.IpNetwork
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.http.server.reactive.ServerHttpRequestDecorator
import reactor.netty.http.server.HttpServerRequest
import java.net.InetSocketAddress

internal fun allowedPeer(request: ServerHttpRequest, trusted: List<IpNetwork>, allowed: List<IpNetwork>): Boolean {
    val address = sourceAddress(request, trusted) ?: return false
    return allowed.any { it.contains(address) }
}

internal fun sourceAddress(request: ServerHttpRequest, trusted: List<IpNetwork>): ByteArray? {
    // Read the connected socket even when a server customizer has rewritten the request's remoteAddress.
    val netty = ServerHttpRequestDecorator.getNativeRequest<HttpServerRequest>(request)
    var address: ByteArray? = null
    netty.withConnection { address = (it.channel().remoteAddress() as? InetSocketAddress)?.address?.address }
    val peer = address ?: return null
    if (trusted.none { it.contains(peer) }) return peer
    val hops = request.headers["X-Forwarded-For"].orEmpty().flatMap { it.split(',') }
    if (hops.size > 32) return null
    var current = peer
    for (hop in hops.asReversed()) {
        if (trusted.none { it.contains(current) }) break
        current = IpNetwork.literal(hop.trim()) ?: return null
    }
    // A trusted proxy with no client hop cannot vouch for its own clients.
    return current.takeIf { hops.isNotEmpty() }
}
