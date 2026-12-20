package org.zooway.control.api.admin.routing

import org.zooway.common.access.BusinessPool
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.routing.pools.BusinessPoolConfig
import org.zooway.control.accounts.operator
import org.zooway.control.routing.pools.BusinessPoolService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/accounts/business-pools")
internal class BusinessPoolAdminController(
    private val credentials: AccountCredentialsService,
    private val pools: BusinessPoolService,
) {
    @GetMapping
    fun list(request: HttpServletRequest): List<BusinessPool> {
        credentials.admin(request)
        return pools.list()
    }

    @GetMapping("/endpoints")
    fun endpoints(request: HttpServletRequest, @RequestParam publicModel: String, @RequestParam api: String): Set<String> {
        credentials.admin(request)
        return pools.endpoints(publicModel, api)
    }

    @PostMapping("/{id}/preview")
    fun preview(request: HttpServletRequest, @PathVariable id: UUID, @RequestBody pool: BusinessPoolConfig) =
        pools.preview("pricing" in request.operator().permissions, id, pool)

    @PutMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun save(request: HttpServletRequest, @PathVariable id: UUID, @RequestBody pool: BusinessPoolConfig) {
        pools.save("pricing" in request.operator().permissions, id, pool)
    }

    @DeleteMapping("/{id}/routing")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun publishedOrder(request: HttpServletRequest, @PathVariable id: UUID) {
        credentials.admin(request)
        pools.publishedOrder(id)
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun remove(request: HttpServletRequest, @PathVariable id: UUID) {
        credentials.admin(request)
        pools.remove(id)
    }
}
