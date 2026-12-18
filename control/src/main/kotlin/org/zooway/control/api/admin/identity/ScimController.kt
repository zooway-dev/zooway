package org.zooway.control.api.admin.identity

import org.zooway.common.access.SCIM_BASE
import org.zooway.common.access.SCIM_MEDIA
import org.zooway.control.config.ScimApi
import org.zooway.control.directory.scim.ScimResourceFacade
import org.zooway.control.directory.scim.scimSource
import jakarta.servlet.http.HttpServletRequest
import java.net.URI
import java.util.UUID
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import tools.jackson.databind.JsonNode

@ScimApi
@RestController
@RequestMapping("$SCIM_BASE/{sourceId}", produces=[SCIM_MEDIA, MediaType.APPLICATION_JSON_VALUE])
internal class ScimController(private val resources: ScimResourceFacade) {
    @GetMapping("/{resource}", "/{resource}/{id}")
    fun read(request: HttpServletRequest, @PathVariable resource: String, @PathVariable(required=false) id: String?,
             @RequestParam query: Map<String,String>) = resources.read(request.scimSource(), resource, id, query)

    @PostMapping("/{resource}")
    fun create(request: HttpServletRequest, @PathVariable resource: String, @RequestBody body: JsonNode): ResponseEntity<JsonNode> {
        val result = resources.write(request.scimSource(),resource,null,"POST",body)
        return ResponseEntity.created(URI.create(result.path("meta").path("location").asString())).body(result)
    }

    @RequestMapping("/{resource}/{id}", method=[RequestMethod.PUT, RequestMethod.PATCH])
    fun change(request: HttpServletRequest, @PathVariable resource: String, @PathVariable id: UUID, @RequestBody body: JsonNode) =
        resources.write(request.scimSource(),resource,id,request.method,body)

    @DeleteMapping("/{resource}/{id}")
    fun delete(request: HttpServletRequest, @PathVariable resource: String, @PathVariable id: UUID): ResponseEntity<Void> {
        resources.delete(request.scimSource(),resource,id)
        return ResponseEntity.noContent().build()
    }
}
