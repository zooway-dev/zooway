package org.zooway.common.metrics

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class HostTcpMetricTest {
    @Test @EnabledOnOs(OS.WINDOWS)
    fun `forcibly stopping the JVM releases its working directory and the native sampler exits within six seconds`(@TempDir root: Path) {
        val work = Files.createDirectory(root.resolve("working-directory"))
        val marker = root.resolve("native-pid")
        val classpath = listOf(WindowsTcpSamplerProcess::class.java, WindowsTcpCounter::class.java).joinToString(File.pathSeparator) {
            Path.of(it.protectionDomain.codeSource.location.toURI()).toString()
        }
        val java = Path.of(System.getProperty("java.home"), "bin", "java.exe")
        val jvm = ProcessBuilder(java.toString(), "-cp", classpath, WindowsTcpSamplerProcess::class.java.name, marker.toString())
            .directory(work.toFile()).redirectErrorStream(true).redirectOutput(root.resolve("sampler.log").toFile()).start()
        try {
            assertTrue(jvm.waitFor(60, TimeUnit.SECONDS), "Probe JVM timed out")
            assertEquals(WindowsTcpSamplerProcess.HALT_STATUS, jvm.exitValue()) { Files.readString(root.resolve("sampler.log")) }
            val releasedBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            val (owner, pid, started) = Files.readAllLines(marker).map { it.toLong() }
            assertEquals(jvm.pid(), owner)
            // The child can have exited before the test JVM opens its PID. Compare creation time in case of PID reuse.
            val native = ProcessHandle.of(pid).orElse(null)?.takeUnless {
                val current = it.info().startInstant().orElse(null)
                current != null && current.toEpochMilli() != started
            }
            // Windows can signal process termination briefly before releasing directory handles. Both must finish.
            while (true) {
                try { Files.delete(work); break } catch (busy: FileSystemException) {
                    if (System.nanoTime() >= releasedBy) throw busy
                    Thread.sleep(10)
                }
            }
            if (native != null && native.isAlive) {
                native.onExit().get((releasedBy - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            }
        } finally {
            jvm.destroyForcibly()
        }
    }

    @Test fun `Windows combines the two typed gauges and treats missing counters as unknown`() {
        assertEquals(49L, WindowsTcpCounter.parse("\"11/27/2026 07:20:01\",\"12.000000\",\"37.000000\""))
        assertEquals(0L, WindowsTcpCounter.parse("\"time\",\"0,000000\",\"0,000000\""))
        assertNull(WindowsTcpCounter.parse("\"(PDH-CSV 4.0)\",\"IPv4\",\"IPv6\""))
        assertNull(WindowsTcpCounter.parse("\"time\",\" \",\"7.000000\""))
    }

    @Test fun `network namespace TCP sample reads the named kernel gauge and keeps missing unknown`(@TempDir root: Path) {
        val snmp = root.resolve("snmp")
        assertNull(JvmNodeMetrics.activeTcp(snmp))
        Files.writeString(snmp, "Ip: x\nIp: 7\nTcp: ActiveOpens CurrEstab InSegs\nTcp: 300 12 410\n")
        assertEquals(12L, JvmNodeMetrics.activeTcp(snmp))
        Files.writeString(snmp, "Tcp: CurrEstab ActiveOpens\nTcp: 0 99\n")
        assertEquals(0L, JvmNodeMetrics.activeTcp(snmp))
        Files.writeString(snmp, "Tcp: InSegs\nTcp: 200\n")
        assertNull(JvmNodeMetrics.activeTcp(snmp))
    }
}
