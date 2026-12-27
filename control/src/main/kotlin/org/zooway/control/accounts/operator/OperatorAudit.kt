package org.zooway.control.accounts.operator

import org.zooway.common.access.WebAudience
import org.zooway.common.access.operatorAllows
import org.zooway.common.access.publicIdentityLogin
import org.zooway.common.config.ADMIN_API_PREFIX
import org.zooway.common.delegation.DIAGNOSTIC_AUTHORIZATION_PATH
import org.zooway.common.delegation.DIAGNOSTIC_OPERATOR_HEADER
import org.zooway.common.delegation.DIAGNOSTIC_REPORT_PATH
import org.zooway.control.accounts.CatalogTokens
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.accounts.bearer
import org.zooway.control.accounts.operator
import org.zooway.control.audit.AuditAttempt
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.config.ScimApi
import org.zooway.control.http.PAGE_OUTCOME
import org.zooway.control.http.forbidden
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.stereotype.Component
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

@Component
internal class OperatorAudit(private val credentials: AccountCredentialsService, private val catalog: CatalogTokens,
                            private val audit: OperatorAuditRepo) : HandlerInterceptor, WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(this).addPathPatterns("/admin/**", DIAGNOSTIC_AUTHORIZATION_PATH, DIAGNOSTIC_REPORT_PATH)
    }

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        if (handler !is HandlerMethod) return true
        if (handler.beanType.isAnnotationPresent(ScimApi::class.java)) return true
        val route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE).toString()
        val permissionRoute = if (route.startsWith(ADMIN_API_PREFIX + "/"))
            "/admin" + route.removePrefix(ADMIN_API_PREFIX) else route
        if (request.method == "POST" && permissionRoute in sessionRoutes) return true
        if (route.startsWith("$ADMIN_API_PREFIX/") && request.requestURI == route &&
            publicIdentityLogin(WebAudience.ADMIN,request.method,route.removePrefix(ADMIN_API_PREFIX))) return true
        val person = if (route == DIAGNOSTIC_AUTHORIZATION_PATH || route == DIAGNOSTIC_REPORT_PATH) {
            catalog.service(request)
            credentials.operatorSession(request.bearer(DIAGNOSTIC_OPERATOR_HEADER))
        } else credentials.forwarded(request, WebAudience.ADMIN)?.operator() ?: credentials.operatorSession(request.bearer())
        request.setAttribute(OperatorIdentity::class.java.name, person)
        val allowed = operatorAllows(person.permissions,permissionRoute,request.method)
        if (request.method !in writeMethods && allowed && permissionRoute !in auditedReadRoutes) return true
        val variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
        val targets = variables.orEmpty().entries.filter { it.key in publicTargetVariables }
            .map { "${it.key}=${it.value.toString().take(256)}" }.toMutableList()
        for (key in listOf("id","purpose","reference","endpointId","publicModel")) {
            request.getParameter(key)?.let { targets.add("$key=${it.take(256)}") }
        }
        val target = targets.joinToString()
        // An interrupted operation keeps the default status (-1) until a real HTTP result is known.
        val attempt = audit.beginOperatorAudit(request, person.userId, person.login, route, target)
        if (!allowed) {
            audit.finishOperatorAudit(attempt,403)
            forbidden()
        }
        return true
    }

    override fun afterCompletion(request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception?) {
        val attempt = request.getAttribute(AuditAttempt::class.java.name) as? AuditAttempt ?: return
        val status = request.getAttribute(PAGE_OUTCOME) as? Int ?: if (ex != null && response.status < 400) 500 else response.status
        audit.finishOperatorAudit(attempt,status,request.getAttribute(targetDetails) as? String)
    }

    companion object {
        private val sessionRoutes = setOf("/admin/auth/login", "/admin/auth/bootstrap", "/admin/auth/change-password")
        private val auditedReadRoutes = setOf("/admin/accounts/keys/{keyId}/owner","/admin/accounts/users/{userId}",
            "/admin/me/navigation-preferences","/admin/settings/site/navigation",
            "/admin/accounts/users/{userId}/key-impact")
        // A route can carry a redeemable code. Only existing business identifiers may enter permanent audit history.
        private val publicTargetVariables = setOf("id","binding","resource","team","teamId","user","userId","keyId","member",
            "scope","endpoint","operation","requestId","ruleId","providerConcurrencyKey","kind","reference","week","adjustment")
        const val targetDetails = "org.zooway.control.accounts.operatorTarget"
        private val writeMethods = setOf("POST", "PUT", "PATCH", "DELETE")
    }
}
