package org.zooway.common.config

import java.util.Properties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class IoUringSettingsTest {
    object Available { @JvmStatic fun isAvailable() = true }
    object Unavailable { @JvmStatic fun isAvailable() = false }

    private val overrides = mapOf("ZOOWAY_IO_URING_ACCEPT_MULTISHOT" to "true",
        "ZOOWAY_IO_URING_CQ_SIZE" to "8192", "ZOOWAY_IO_URING_WORKERS" to "3")

    @Test fun `a deployment without the optional transport leaves JVM properties untouched`() {
        val properties = Properties()
        applyIoUringSettings(null, properties, overrides, 2)
        assertTrue(properties.isEmpty())
    }

    @Test fun `native disable and kernel fallback preserve Reactor worker sizing`() {
        val disabled = Properties().apply { setProperty("reactor.netty.native", "false") }
        applyIoUringSettings(Available::class.java, disabled, overrides, 2)
        assertEquals(1, disabled.size)
        val fallback = Properties()
        applyIoUringSettings(Unavailable::class.java, fallback, overrides, 2)
        assertNull(fallback.getProperty("reactor.netty.ioWorkerCount"))
    }

    @Test fun `available native transport scales with the JVM processor budget`() {
        for ((processors, workers) in listOf(1 to 2, 2 to 2, 8 to 8)) {
            val defaults = Properties()
            applyIoUringSettings(Available::class.java, defaults, emptyMap(), processors)
            assertEquals("false", defaults.getProperty("io.netty.iouring.acceptMultiShotEnabled"))
            assertEquals("16384", defaults.getProperty("io.netty.iouring.cqSize"))
            assertEquals(workers.toString(), defaults.getProperty("reactor.netty.ioWorkerCount"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " \t "])
    fun `blank environment values select defaults and preserve explicit JVM properties`(blank: String) {
        val environment = overrides.mapValues { blank }
        val defaults = Properties()
        applyIoUringSettings(Available::class.java, defaults, environment, 8)
        assertEquals("false", defaults.getProperty("io.netty.iouring.acceptMultiShotEnabled"))
        assertEquals("16384", defaults.getProperty("io.netty.iouring.cqSize"))
        assertEquals("8", defaults.getProperty("reactor.netty.ioWorkerCount"))

        val explicit = mapOf("io.netty.iouring.acceptMultiShotEnabled" to "true",
            "io.netty.iouring.cqSize" to "8192", "reactor.netty.ioWorkerCount" to "3")
        val properties = Properties().apply { putAll(explicit) }
        applyIoUringSettings(Available::class.java, properties, environment, 8)
        assertEquals(explicit, properties)
    }

    @Test fun `environment overrides defaults and explicit JVM properties take precedence`() {
        val configured = Properties()
        applyIoUringSettings(Available::class.java, configured, overrides, 2)
        assertEquals("true", configured.getProperty("io.netty.iouring.acceptMultiShotEnabled"))
        assertEquals("8192", configured.getProperty("io.netty.iouring.cqSize"))
        assertEquals("3", configured.getProperty("reactor.netty.ioWorkerCount"))
        val explicit = Properties().apply {
            setProperty("io.netty.iouring.acceptMultiShotEnabled", "false")
            setProperty("io.netty.iouring.cqSize", "4096")
            setProperty("reactor.netty.ioWorkerCount", "4")
        }
        applyIoUringSettings(Available::class.java, explicit, overrides, 2)
        assertEquals("false", explicit.getProperty("io.netty.iouring.acceptMultiShotEnabled"))
        assertEquals("4096", explicit.getProperty("io.netty.iouring.cqSize"))
        assertEquals("4", explicit.getProperty("reactor.netty.ioWorkerCount"))
    }
}
