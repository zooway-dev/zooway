package org.zooway.control.accounts.operator

import java.util.UUID
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode

@Service
internal class NavigationService(private val manager: NavigationManager) {
    fun session(user: UUID, digest: String) = manager.session(user, digest)

    fun read(user: UUID, digest: String, site: Boolean) = manager.read(user, digest, site)

    fun save(user: UUID, digest: String, site: Boolean, body: JsonNode) =
        manager.save(user, digest, site, navigationUpdate(body))
}
