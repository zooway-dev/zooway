package org.zooway.control.api.internal.access

import org.zooway.common.access.*
import org.zooway.common.observability.AttemptRef
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.operator.OperatorSessionAccessService
import org.zooway.control.accounts.keys.PortalKeyService
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*

@RestController
internal class GatewayWebSessionsController(
    private val accounts: AccountCredentialsService,
    private val operators: OperatorSessionAccessService,
    private val keys: PortalKeyService,
) {
    @PostMapping(WebSession.LOOKUP)
    fun lookup(request: HttpServletRequest, @RequestBody query: WebSessionLookup): WebSession {
        accounts.gateway(request)
        return accounts.lookup(query.audience, query.digest)
    }

    @PostMapping(WebSession.PLAYGROUND)
    fun playground(request: HttpServletRequest, @PathVariable team: UUID, @RequestBody query: WebSessionLookup): ModelKeyIdentity {
        accounts.gateway(request)
        if (query.audience != WebAudience.PORTAL) org.zooway.control.http.forbidden()
        return keys.playground(query.digest, team)
    }

    @PostMapping(WebSession.OPERATOR_GRANTS)
    fun grants(request: HttpServletRequest, @RequestBody query: OperatorGrantLookup): Set<String> {
        accounts.gateway(request)
        return operators.grants(query)
    }

    @PostMapping(WebSession.DENIAL)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun denied(request: HttpServletRequest, @RequestBody event: OperatorDenial) {
        accounts.gateway(request)
        operators.denied(request.getHeader("X-Request-Id")?.takeIf(AttemptRef::validId).orEmpty(), event)
    }
}
