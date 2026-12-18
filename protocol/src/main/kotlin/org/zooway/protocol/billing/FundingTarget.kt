package org.zooway.protocol.billing

import org.zooway.common.media.MediaPrepaidLimits
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal fun MediaPrepaidLimits.checkTarget(provider: String, model: String, outboundModel: String) {
    if (target() != MediaPrepaidLimits.Target(provider, model, outboundModel)) {
        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Protocol catalog differs from the prepaid media target")
    }
}
