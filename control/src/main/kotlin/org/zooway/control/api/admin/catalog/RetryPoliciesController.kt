package org.zooway.control.api.admin.catalog

import org.zooway.common.catalog.RuntimeCatalog.ChatFailover
import org.zooway.common.catalog.RuntimeCatalog.TaskRetryRule
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.catalog.policy.CatalogRetryService
import org.zooway.control.http.catalogTag
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/catalog")
internal class RetryPoliciesController(private val tokens: CatalogTokens, private val policies: CatalogRetryService) {
    @GetMapping("/task-retry-rules")
    fun rules(request: HttpServletRequest): ResponseEntity<List<TaskRetryRule>> {
        tokens.admin(request)
        return response(policies.rules())
    }

    @PutMapping("/task-retry-rules")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun replace(request: HttpServletRequest, @RequestBody rules: List<TaskRetryRule>) {
        tokens.admin(request)
        policies.replace(rules, precondition(request))
    }

    @GetMapping("/chat-failover")
    fun chat(request: HttpServletRequest): ResponseEntity<ChatFailover> {
        tokens.admin(request)
        return response(policies.chat())
    }

    @PutMapping("/chat-failover")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun chat(request: HttpServletRequest, @RequestBody policy: ChatFailover) {
        tokens.admin(request)
        policies.chat(policy, precondition(request))
    }

    private fun precondition(request: HttpServletRequest): (Long) -> Boolean {
        val header = request.getHeader(HttpHeaders.IF_MATCH)
        val tags = header?.split(',')?.map(String::trim).orEmpty()
        return { revision -> header == null || header == "*" || catalogTag(revision) in tags }
    }

    private fun <T : Any> response(version: Pair<Long, T>): ResponseEntity<T> =
        ResponseEntity.ok().eTag(catalogTag(version.first)).cacheControl(CacheControl.noStore()).body(version.second)
}
