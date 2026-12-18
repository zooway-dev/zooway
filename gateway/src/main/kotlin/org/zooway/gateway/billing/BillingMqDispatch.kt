package org.zooway.gateway.billing

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.NativeUsageItem
import org.zooway.common.billing.mq.BillingMqMessage
import org.zooway.common.billing.mq.BillingMqNode
import org.zooway.common.billing.mq.BillingMqUnavailable
import org.zooway.common.observability.AttemptRef
import reactor.core.publisher.Mono

/** The same subscription carries the chosen key through either an embedded call or an authenticated private hop. */
internal fun <T:Any> Mono<T>.admitBilling(endpoint: String, kind: String? = null, api: String? = null, task: String? = null): Mono<T> {
    val mq = BillingMqNode.active ?: return this
    if (BillingMode.current!=BillingMode.FULL) return this
    return Mono.deferContextual { context ->
        mq.requireReady()
        val ref = context.getOrEmpty<AttemptRef>(AttemptRef::class.java).orElse(null)
            ?: return@deferContextual Mono.error(BillingMqUnavailable())
        val native = NativeUsageItem.identify(kind,endpoint,ref.attemptId(),api,null,task)
        val key = BillingMqMessage.key(null,native,ref.requestId())
        this.contextWrite { it.put(BillingMqMessage.KEY_HEADER,key) }
    }
}
