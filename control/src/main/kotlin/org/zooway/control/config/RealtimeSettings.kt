package org.zooway.control.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("control.realtime")
class RealtimeSettings(
    val pendingAudioSeconds: Int = 15,
    val sessionAudioSeconds: Int = 120,
    val maxRounds: Int = 32,
)
