package org.zooway.protocol.provider.deepseek

import org.zooway.protocol.catalog.factory.ProviderTransportFactory
import org.springframework.stereotype.Component

internal const val DEEPSEEK_OFFICIAL = "deepseek-official"

@Component
internal class DeepSeekTransport : ProviderTransportFactory {
    override val providerId = DEEPSEEK_OFFICIAL
    override val probeToolChoiceSeparately = true
}
