package org.zooway.common.config

import org.springframework.beans.factory.annotation.Value

class DelegationSettings(
    @param:Value("\${protocol.gateway-token}") val gatewayToken: String,
    @param:Value("\${protocol.batch.max-line-bytes:\${PROTOCOL_BATCH_MAX_LINE_BYTES:8388608}}") val maxBatchLineBytes: Int,
    @param:Value("\${protocol.media.max-json-bytes:67108864}") val maxMediaJsonBytes: Int,
)
