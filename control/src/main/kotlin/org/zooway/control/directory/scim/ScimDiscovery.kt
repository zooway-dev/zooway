package org.zooway.control.directory.scim

import org.zooway.common.access.SCIM_GROUP
import org.zooway.common.access.SCIM_USER
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

private val codec = JsonMapper.shared()
private const val CORE = "urn:ietf:params:scim:schemas:core:2.0:"

internal fun scimList(start: Int, total: Long, rows: List<JsonNode>): ObjectNode = codec.createObjectNode().apply {
    putArray("schemas").add(SCIM_LIST)
    put("totalResults", total).put("startIndex",start).put("itemsPerPage",rows.size)
    set("Resources",codec.valueToTree(rows))
}

internal fun scimDiscovery(resource: String, id: String?): JsonNode {
    if (resource == "ServiceProviderConfig") return codec.valueToTree(mapOf(
        "schemas" to listOf(CORE + resource), "patch" to mapOf("supported" to true),
        "bulk" to mapOf("supported" to false,"maxOperations" to 0,"maxPayloadSize" to 0),
        "filter" to mapOf("supported" to true,"maxResults" to 200), "changePassword" to mapOf("supported" to false),
        "sort" to mapOf("supported" to false), "etag" to mapOf("supported" to false),
        "authenticationSchemes" to listOf(mapOf("type" to "oauthbearertoken", "name" to "Bearer", "description" to "Source credential"))))
    val rows: List<JsonNode> = when(resource) {
        "ResourceTypes" -> listOf("User" to SCIM_USER,"Group" to SCIM_GROUP).map { (name, schema) ->
            codec.valueToTree(mapOf("schemas" to listOf(CORE + "ResourceType"),"id" to name,"name" to name,
                "endpoint" to "/${name}s","schema" to schema))
        }
        "Schemas" -> listOf(schema("User", SCIM_USER), schema("Group", SCIM_GROUP))
        else -> scimMissing()
    }
    if (id != null) return rows.firstOrNull { it.path("id").asString() == id } ?: scimMissing()
    return scimList(1,rows.size.toLong(),rows)
}

private fun schema(name: String, id: String): ObjectNode {
    fun attribute(field: String, type: String = "string", required: Boolean = false, many: Boolean = false,
                  mutability: String = "readWrite", children: List<ObjectNode> = emptyList()): ObjectNode =
        codec.createObjectNode().apply {
            put("name",field).put("type",type).put("multiValued",many).put("required",required)
                .put("mutability",mutability).put("returned","default").put("uniqueness",if (field == "userName") "server" else "none")
            if (type == "string") put("caseExact",field == "id" || field == "externalId")
            if (children.isNotEmpty()) set("subAttributes", codec.valueToTree(children))
        }
    val fields = mutableListOf(attribute("id", mutability="readOnly"),attribute("externalId", mutability="immutable"),
        attribute("displayName",required=name=="Group"))
    if (name == "User") {
        fields += attribute("userName", required=true, mutability="immutable")
        fields += attribute("active","boolean")
        fields += attribute("emails","complex",many=true,children=listOf(attribute("value"),attribute("type"),attribute("primary","boolean")))
        fields += attribute("groups","complex",many=true,mutability="readOnly",children=listOf(attribute("value"),attribute("display"),attribute("type")))
    } else fields += attribute("members","complex",many=true,children=listOf(attribute("value"),attribute("type")))
    return codec.createObjectNode().apply {
        putArray("schemas").add(CORE + "Schema")
        put("id",id).put("name",name)
        set("attributes",codec.valueToTree(fields))
    }
}
