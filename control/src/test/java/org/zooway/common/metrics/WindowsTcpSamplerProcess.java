package org.zooway.common.metrics;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;

/** Halt this JVM while an observed native sample is in progress, bypassing close() and shutdown hooks. */
public final class WindowsTcpSamplerProcess {
    public static final int HALT_STATUS = 73;

    public static void main(String[] args) throws Exception {
        try (var counter = WindowsTcpCounter.open()) {
            if (counter == null) throw new IllegalStateException("Windows TCP counters unavailable");
            // A kill during startup can close the pipe before the first sample, masking a live long-running reader.
            long warm = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
            while (counter.read() == null && System.nanoTime() < warm) Thread.sleep(20);
            if (counter.read() == null) throw new IllegalStateException("No native TCP sample received");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline) {
                try (var children = ProcessHandle.current().children()) {
                    var child = children.filter(p -> p.info().command().map(exe ->
                            Path.of(exe).getFileName().toString().equalsIgnoreCase("typeperf.exe")).orElse(false)).findFirst();
                    if (child.isPresent()) {
                        Thread.sleep(150);
                        var nativeProcess = child.get();
                        var started = nativeProcess.info().startInstant();
                        if (started.isEmpty() || !nativeProcess.isAlive()) continue;
                        Path marker = Path.of(args[0]);
                        Path written = marker.resolveSibling("writing-pid");
                        Files.writeString(written, ProcessHandle.current().pid() + "\n" + nativeProcess.pid() + "\n" +
                                started.get().toEpochMilli());
                        Files.move(written, marker, StandardCopyOption.ATOMIC_MOVE);
                        Runtime.getRuntime().halt(HALT_STATUS);
                    }
                }
                Thread.sleep(5);
            }
            throw new IllegalStateException("Native TCP sampler did not start");
        }
    }
}
