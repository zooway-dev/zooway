package org.zooway.control.api.admin.observability

import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.reporting.RuntimeNodeHistoryQuery
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*
import java.time.Instant

@RestController
internal class ClusterNodesController(private val accounts: AccountCredentialsService, private val nodes: RuntimeNodeHistoryQuery) {
    @GetMapping("/admin/cluster/nodes")
    fun overview(request: HttpServletRequest, @RequestParam(required = false) from: Instant?,
                 @RequestParam(required = false) to: Instant?): Map<String,Any?> {
        accounts.admin(request)
        return nodes.overview(from = from, to = to)
    }
}
