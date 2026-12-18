package org.zooway.gateway.billing

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.springframework.core.NestedExceptionUtils

internal fun Throwable.rootCauseType(): String = NestedExceptionUtils.getMostSpecificCause(this).javaClass.simpleName

internal fun AtomicLong.claimWarningSecond(): Boolean {
    val now = System.nanoTime()
    val next = get()
    return now - next >= 0 && compareAndSet(next, now + TimeUnit.SECONDS.toNanos(1))
}
