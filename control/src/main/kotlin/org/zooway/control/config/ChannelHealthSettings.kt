package org.zooway.control.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("control.routing")
class ChannelHealthSettings(
    val credentialCooldown: Duration = Duration.ofMinutes(30),
    val billingCooldown: Duration = Duration.ofMinutes(30),
    val permissionCooldown: Duration = Duration.ofMinutes(10),
    val rateCooldown: Duration = Duration.ofSeconds(30),
    val serverCooldown: Duration = Duration.ofSeconds(10),
    val serverWindow: Duration = Duration.ofSeconds(10),
    val serverThreshold: Int = 3,
    val probeTtl: Duration = Duration.ofSeconds(305),
    val snapshotGrace: Duration = Duration.ofSeconds(60),
)
