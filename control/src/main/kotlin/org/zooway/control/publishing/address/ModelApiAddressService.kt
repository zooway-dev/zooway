package org.zooway.control.publishing.address

import org.zooway.control.config.SystemConfigRepo
import java.net.URI
import java.security.SecureRandom
import java.util.HexFormat
import org.springframework.stereotype.Service

@Service
internal class ModelApiAddressService(private val config: SystemConfigRepo, private val client: ModelApiAddressClient) {
    private val random = SecureRandom()

    fun baseUrl() = config.baseUrl()

    fun save(base: String) {
        config.patchSite(mapOf("baseUrl" to base))
    }

    fun check(target: URI, confirms: (String, String?) -> Boolean): ModelApiAddressCheck {
        val challenge = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))
        return client.check(target, challenge, confirms)
    }
}
