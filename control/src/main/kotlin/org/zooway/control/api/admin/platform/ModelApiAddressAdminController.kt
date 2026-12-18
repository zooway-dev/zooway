package org.zooway.control.api.admin.platform

import org.zooway.control.accounts.operator.OperatorAudit
import org.zooway.control.publishing.ModelApiAddressFacade
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/admin/settings/model-api-base")
internal class ModelApiAddressAdminController(private val address: ModelApiAddressFacade) {
    data class Update(val baseUrl: String? = null)
    data class Check(val origin: String? = null)

    @GetMapping
    fun current() = address.current()

    @PutMapping
    fun save(@RequestBody update: Update, request: HttpServletRequest) = address.save(update.baseUrl).also {
        request.setAttribute(OperatorAudit.targetDetails, it.baseUrl)
    }

    @PostMapping("/check")
    fun check(@RequestBody(required = false) input: Check?, request: HttpServletRequest) = address.check(input?.origin).also {
        request.setAttribute(OperatorAudit.targetDetails, "${it.checkedUrl} ${it.code}")
    }
}
