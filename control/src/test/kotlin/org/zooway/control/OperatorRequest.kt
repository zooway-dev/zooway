package org.zooway.control

import org.zooway.control.accounts.OperatorIdentity
import org.zooway.common.access.operatorPermissions
import org.springframework.mock.web.MockHttpServletRequest
import java.util.UUID

/** Unit tests which directly invoke a controller supply the principal normally verified by OperatorAudit. */
internal fun MockHttpServletRequest.asTestOperator(): MockHttpServletRequest = apply {
    setAttribute(OperatorIdentity::class.java.name,OperatorIdentity(UUID.fromString("00000000-0000-0000-0000-000000000001"),"fixture",operatorPermissions))
}
