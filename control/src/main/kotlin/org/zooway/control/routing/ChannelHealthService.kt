package org.zooway.control.routing

import org.zooway.common.routing.ChannelRouting.*
import org.springframework.stereotype.Service

@Service
internal class ChannelHealthService(
    private val manager: ChannelHealthManager,
    private val snapshots: ChannelHealthQuery,
) {
    fun view() = snapshots.view()

    fun report(faults: List<Fault>) = manager.report(faults)

    // Resolve the current catalog fingerprint inside the same transaction as the health row locks.
    fun claim(input: Claim) = manager.claim(input) { snapshots.target(input.endpoint()) }

    fun credentialRotated(endpoint: String, expectedEpoch: Long) =
        manager.credentialRotated(expectedEpoch) { snapshots.credentialScope(endpoint) }
}
