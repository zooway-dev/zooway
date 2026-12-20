package org.zooway.common.metrics;

import org.zooway.common.observability.RuntimeNodeSample;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Only the observer thread owns the pending samples, including shutdown flushes. */
public final class NodeSampling implements AutoCloseable {
    private static volatile RuntimeNodeSample latest;
    private final JvmNodeMetrics jvm;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().name("node-observer").daemon(true).factory());
    private final ArrayDeque<RuntimeNodeSample> pending = new ArrayDeque<>();
    private Consumer<List<RuntimeNodeSample>> submit;
    private ScheduledFuture<?> ticks;
    private boolean firstReport = true, draining, failed;
    private long dropped;

    public NodeSampling(String instance, List<String> modules) { jvm = new JvmNodeMetrics(instance,modules); }

    public NodeSampling(String instance, List<String> modules, java.util.UUID sampleId) { jvm = new JvmNodeMetrics(instance,modules,sampleId); }

    public void start(Duration interval, int batchSize, Supplier<Map<String,Object>> netty, Supplier<Long> inFlight,
                      boolean exposePrometheus, Consumer<List<RuntimeNodeSample>> submit) {
        if (batchSize < 1 || batchSize > RuntimeNodeSample.MAX_BATCH_SIZE || interval.toMillis() < 1)
            throw new IllegalArgumentException("Positive node sample interval and report batch size of 1–16 required");
        long reportMs = interval.multipliedBy(batchSize).toMillis();
        if (reportMs > Duration.ofDays(3).toMillis()) throw new IllegalArgumentException("Report interval exceeds sample retention");
        this.submit = submit;
        ticks = worker.scheduleWithFixedDelay(() -> {
            try {
                var sample = jvm.capture(netty.get(),inFlight.get(),exposePrometheus);
                sample.data().put("reportIntervalMs", reportMs);
                latest = sample;
                if (pending.size() == RuntimeNodeSample.MAX_BATCH_SIZE) {
                    pending.removeFirst();
                    dropped++;
                }
                pending.addLast(sample);
            } catch (RuntimeException failure) {
                System.getLogger("node-observer").log(System.Logger.Level.WARNING,
                    "Node sampling failed ({0})", failure.getClass().getSimpleName());
            }
            if (firstReport || draining || pending.size() >= batchSize) flush();
        }, Math.min(1000,interval.toMillis()),interval.toMillis(),TimeUnit.MILLISECONDS);
    }

    public void beginDrain() {
        worker.execute(() -> {
            draining = true;
            flush();
        });
    }

    private void flush() {
        if (pending.isEmpty()) return;
        try {
            submit.accept(List.copyOf(pending));
            pending.clear();
            firstReport = false;
            failed = false;
            if (dropped > 0) System.getLogger("node-observer").log(System.Logger.Level.WARNING,
                "Node reporting resumed after dropping {0} oldest samples", dropped);
            dropped = 0;
        } catch (RuntimeException failure) {
            if (!failed) System.getLogger("node-observer").log(System.Logger.Level.WARNING,
                "Node report pending retry ({0})", failure.getClass().getSimpleName());
            failed = true;
        }
    }

    public static String prometheus() {
        var sample = latest;
        var text = new StringBuilder(BusinessMetrics.prometheus());
        if (sample == null) return text.toString();
        for (String section : List.of("hostMetrics","jvm","netty","control")) {
            append(text,"zooway_node_" + snakeCase(section),sample.data().get(section));
        }
        return text.toString();
    }

    private static void append(StringBuilder text, String prefix, Object value) {
        if (value instanceof Number number && Double.isFinite(number.doubleValue())) {
            text.append("# TYPE ").append(prefix).append(" gauge\n").append(prefix).append(' ').append(number).append('\n');
        } else if (value instanceof List<?> pools && prefix.equals("zooway_node_netty_client_pools")) {
            appendPools(text, prefix, pools);
        } else if (value instanceof Map<?,?> fields) {
            for (var field : fields.entrySet()) {
                String key = String.valueOf(field.getKey());
                // Only fixed metric fields become names. Collector names, pool addresses and JVM identity are metadata.
                if (key.equals("namedPools") || key.equals("collectors") || !key.chars().allMatch(c -> c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9')) continue;
                append(text,prefix + "_" + snakeCase(key),field.getValue());
            }
        }
    }

    private static void appendPools(StringBuilder text, String prefix, List<?> pools) {
        for (String field : List.of("active", "idle", "pending", "max", "acquireP99Ms")) {
            String metric = prefix + "_" + snakeCase(field);
            boolean first = true;
            for (var row : pools) {
                if (!(row instanceof Map<?,?> pool) || !(pool.get("name") instanceof String name)
                        || !(pool.get(field) instanceof Number value) || !Double.isFinite(value.doubleValue())) continue;
                if (first) text.append("# TYPE ").append(metric).append(" gauge\n");
                first = false;
                String label = name.replace("\\","\\\\").replace("\n","\\n").replace("\"","\\\"");
                text.append(metric).append("{pool=\"").append(label).append("\"} ").append(value).append('\n');
            }
        }
    }

    private static String snakeCase(String word) {
        var name = new StringBuilder();
        for (char c : word.toCharArray()) {
            if (Character.isUpperCase(c)) name.append('_');
            name.append(Character.toLowerCase(c));
        }
        return name.toString();
    }

    @Override public void close() {
        if (ticks != null) ticks.cancel(false);
        worker.execute(() -> {
            flush();
            if (!pending.isEmpty()) System.getLogger("node-observer").log(System.Logger.Level.WARNING,
                "Node reporting stopped with {0} unconfirmed samples and {1} previously dropped", pending.size(), dropped);
        });
        worker.shutdown();
        try {
            if (!worker.awaitTermination(5, TimeUnit.SECONDS))
                System.getLogger("node-observer").log(System.Logger.Level.WARNING, "Node reporting stop deadline reached");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            abort();
        }
    }

    /** Local cleanup only, including when runtime resources are already unavailable. */
    public void abort() {
        worker.shutdownNow();
        jvm.close();
    }
}
