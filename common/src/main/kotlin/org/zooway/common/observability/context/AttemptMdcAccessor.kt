package org.zooway.common.observability.context

import org.zooway.common.observability.AttemptRef
import io.micrometer.context.ContextRegistry
import io.micrometer.context.ThreadLocalAccessor
import org.slf4j.MDC

/** The Reactor value is also the MDC snapshot. A caller may have set just one of the two fields. */
object AttemptMdcAccessor : ThreadLocalAccessor<AttemptRef> {
    fun register(registry: ContextRegistry = ContextRegistry.getInstance()) {
        registry.registerThreadLocalAccessor(this)
    }

    override fun key() = AttemptRef::class.java

    override fun getValue(): AttemptRef? {
        val requestId = MDC.get("requestId")
        val attemptId = MDC.get("attemptId")
        return if (requestId.isNullOrEmpty() && attemptId.isNullOrEmpty()) null
        else AttemptRef(requestId, attemptId)
    }

    override fun setValue(value: AttemptRef) {
        update("requestId", value.requestId())
        update("attemptId", value.attemptId())
    }

    override fun setValue() {
        update("requestId", null)
        update("attemptId", null)
    }

    private fun update(key: String, value: String?) {
        if (MDC.get(key) == value) return
        if (value == null) MDC.remove(key) else MDC.put(key, value)
    }
}
