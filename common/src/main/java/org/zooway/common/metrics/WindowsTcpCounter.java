package org.zooway.common.metrics;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** The native Windows perf counter tool samples two host-wide gauges off the JVM/node sampling thread. */
final class WindowsTcpCounter implements AutoCloseable {
    private record Reading(long connections, long at) {}
    private final Path executable;
    private final Thread worker;
    private volatile Process process;
    private volatile Reading last;
    private volatile boolean closed;

    static boolean isWindows() { return System.getProperty("os.name", "").startsWith("Windows"); }

    static WindowsTcpCounter open() {
        String root = System.getenv("SystemRoot");
        if (!isWindows() || root == null) return null;
        Path executable = Path.of(root, "System32", "typeperf.exe");
        return Files.isRegularFile(executable) ? new WindowsTcpCounter(executable) : null;
    }

    private WindowsTcpCounter(Path executable) {
        this.executable = executable;
        worker = Thread.ofVirtual().name("windows-tcp-sampler").start(this::collect);
    }

    Long read() {
        var sample = last;
        return sample != null && System.nanoTime() - sample.at < TimeUnit.SECONDS.toNanos(30) ? sample.connections : null;
    }

    private void collect() {
        while (!closed) {
            boolean sampled = false;
            try {
                sampled = readOnce();
            } catch (IOException unavailable) {
                // A standard-user account can lack access to performance counters.
            } catch (InterruptedException stopped) {
                return;
            }
            if (!closed) {
                try { Thread.sleep(sampled ? 10_000 : 60_000); } catch (InterruptedException stopped) { return; }
            }
        }
    }

    private boolean readOnce() throws IOException, InterruptedException {
        // Windows holds a process's working directory open. A forcible JVM stop bypasses close();
        // the child must start outside the service directory and exit after one native sample on its own.
        Process child = new ProcessBuilder(executable.toString(), "\\TCPv4\\Connections Established",
                "\\TCPv6\\Connections Established", "-si", "1", "-sc", "1")
                .directory(executable.getParent().toFile()).redirectErrorStream(true).start();
        process = child;
        try (var rows = child.inputReader(Charset.defaultCharset())) {
            boolean sampled = false;
            String row;
            while (!closed && (row = rows.readLine()) != null) {
                Long count = parse(row);
                if (count != null) {
                    last = new Reading(count, System.nanoTime());
                    sampled = true;
                }
            }
            return !closed && child.waitFor() == 0 && sampled;
        } finally {
            child.destroy();
            process = null;
        }
    }

    static Long parse(String row) {
        if (!row.startsWith("\"") || !row.endsWith("\"") || row.startsWith("\"(PDH-CSV")) return null;
        int first = row.indexOf("\",\"");
        if (first < 0) return null;
        int second = row.indexOf("\",\"", first + 3);
        if (second < 0) return null;
        try {
            long v4 = new BigDecimal(row.substring(first + 3, second).replace(',', '.')).longValueExact();
            long v6 = new BigDecimal(row.substring(second + 3, row.length() - 1).replace(',', '.')).longValueExact();
            return v4 >= 0 && v6 >= 0 ? Math.addExact(v4, v6) : null;
        } catch (ArithmeticException | NumberFormatException invalid) { return null; }
    }

    public void close() {
        closed = true;
        Process child = process;
        if (child != null) child.destroy();
        worker.interrupt();
    }
}
