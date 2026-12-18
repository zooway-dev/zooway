package org.zooway.common.config

import java.util.Properties

/** Netty caches these options when Reactor first probes the native transport, before Spring creates the server. */
fun configureIoUring() {
    applyIoUringSettings(optionalIoUring(), System.getProperties(), System.getenv(), Runtime.getRuntime().availableProcessors())
}

internal fun applyIoUringSettings(
    transport: Class<*>?, properties: Properties, environment: Map<String, String>, processors: Int,
) {
    if (transport == null || !properties.getProperty("reactor.netty.native", "true").toBoolean()) return

    properties.putIfAbsent("io.netty.iouring.acceptMultiShotEnabled",
        environment["ZOOWAY_IO_URING_ACCEPT_MULTISHOT"]?.takeIf(String::isNotBlank) ?: "false")
    properties.putIfAbsent("io.netty.iouring.cqSize",
        environment["ZOOWAY_IO_URING_CQ_SIZE"]?.takeIf(String::isNotBlank) ?: "16384")

    // isAvailable() initializes Netty with the two options above. Its answer also respects kernel/seccomp fallback.
    val available = try {
        transport.getMethod("isAvailable").invoke(null) == true
    } catch (_: ReflectiveOperationException) {
        false
    } catch (_: LinkageError) {
        false
    }
    if (available) {
        properties.putIfAbsent("reactor.netty.ioWorkerCount",
            environment["ZOOWAY_IO_URING_WORKERS"]?.takeIf(String::isNotBlank) ?: maxOf(2, processors).toString())
    }
}

private fun optionalIoUring(): Class<*>? = try {
    Class.forName("io.netty.channel.uring.IoUring", false, Thread.currentThread().contextClassLoader)
} catch (_: ClassNotFoundException) {
    null
} catch (_: LinkageError) {
    null
}
