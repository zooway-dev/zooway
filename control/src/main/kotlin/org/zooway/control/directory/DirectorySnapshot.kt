package org.zooway.control.directory

import org.zooway.control.http.conflict
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

internal const val MAX_DIRECTORY_ENTRIES = 20_000
internal const val LOCAL_SCIM_ID = "~scim-local:"

internal fun directoryFailure(message: String): Nothing = throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message)

internal data class DirectoryPerson(val subject: String, val username: String, val displayName: String = "",
    val email: String = "", val active: Boolean = true, val groups: Set<String> = emptySet(), val scope: String = "default")
internal data class DirectoryGroup(val externalId: String, val name: String, val parentId: String = "", val scope: String = "default")
internal data class DirectorySnapshot(val users: List<DirectoryPerson>, val groups: List<DirectoryGroup>, val scopes: Set<String> = setOf("default"),
    val pendingSubjects: Set<String> = emptySet(), val departedSubjects: Set<String> = emptySet(),
    val verifiedMembershipScopes: Set<String>? = null, val scopeGrants: Set<String>? = null,
    val unreadMappedDepartments: Set<String> = emptySet())
internal data class DirectoryObject(val type: String, val externalId: String, val id: UUID, val payload: JsonNode, val scope: String) {
    fun person(): DirectoryPerson {
        val storedGroups = payload.path("groups")
        val active = payload.path("active")
        if (!storedGroups.isArray || !active.isBoolean) conflict("The stored directory user needs review.")
        val groups = storedGroups.values().mapTo(linkedSetOf()) { item ->
            item.takeIf { it.isString }?.stringValue() ?: conflict("The stored directory membership needs review.")
        }
        return DirectoryPerson(externalId, payload.path("username").asString(), payload.path("displayName").asString(),
            payload.path("email").asString(), active.asBoolean(), groups, scope)
    }
    fun group() = DirectoryGroup(externalId, payload.path("name").asString(), payload.path("parentId").asString(), scope)
    val awaitingDisableReview get() = payload.path("awaitingDisableReview").asBoolean(false)
}

internal data class DirectoryOwnerState(val id: UUID, val active: Boolean, val operator: Boolean, val authorization: String)
internal data class DirectoryTeamState(val id: UUID, val name: String, val parent: UUID)
internal data class DirectoryGrantState(val user: UUID, val team: UUID, val department: String,
    val admin: Boolean, val sources: List<String>)
