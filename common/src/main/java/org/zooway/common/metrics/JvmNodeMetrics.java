package org.zooway.common.metrics;

import static org.zooway.common.metrics.MetricFields.fields;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.UnixOperatingSystemMXBean;
import org.zooway.common.id.UuidV7;
import org.zooway.common.observability.RuntimeNodeSample;
import java.io.IOException;
import java.lang.management.*;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** One sampler per actual JVM, invoked off the request path. Unsupported MXBean measurements stay null. */
public final class JvmNodeMetrics {
    public static final UUID BOOT_ID = UuidV7.create();
    private static final RuntimeMXBean RUNTIME = ManagementFactory.getRuntimeMXBean();
    private static final String HOST = hostname();
    private static final String NETWORK_SCOPE = networkScope();
    private final String instance;
    private final UUID sampleId;
    private final List<String> modules;
    private final GcPauses pauses = new GcPauses();
    private final WindowsTcpCounter windowsTcp;
    private long previousNanos, previousGcMillis;
    private long[] previousNetwork;

    public JvmNodeMetrics(String instance, List<String> modules) {
        this(instance, modules, BOOT_ID);
    }

    public JvmNodeMetrics(String instance, List<String> modules, UUID sampleId) {
        this.sampleId = sampleId;
        this.instance = instance == null || instance.isBlank() ? HOST + "-" + RUNTIME.getPid() : instance;
        this.modules = List.copyOf(modules);
        this.windowsTcp = WindowsTcpCounter.open();
    }

    public RuntimeNodeSample capture(Map<String, Object> netty, Long inFlight, boolean prometheus) {
        var at = Instant.now();
        long now = System.nanoTime();
        long elapsedMs = previousNanos == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(now - previousNanos);
        var host = hostMetrics(elapsedMs, inFlight);
        var jvm = jvmMetrics(elapsedMs);
        previousNanos = now;
        var data = fields("instance",instance, "host",HOST, "pid",RUNTIME.getPid(),
            "startedAt",Instant.ofEpochMilli(RUNTIME.getStartTime()).toString(), "uptimeMs",RUNTIME.getUptime(),
            "hostMetrics",host, "jvm",jvm, "prometheusExposed",prometheus);
        data.put("business", BusinessMetrics.snapshot());
        if (netty != null) data.put("netty", netty);
        if (modules.contains("control")) data.put("control", ControlPoolMetrics.capture());
        return new RuntimeNodeSample(sampleId, at, modules, data);
    }

    private Map<String, Object> hostMetrics(long elapsed, Long inFlight) {
        var base = ManagementFactory.getOperatingSystemMXBean();
        var host = fields("cpuCores",base.getAvailableProcessors(), "load1m",nonnegative(base.getSystemLoadAverage()),
            "inFlight",inFlight,"networkScope",NETWORK_SCOPE,
            "activeTcp",windowsTcp == null ? activeTcp(Path.of("/proc/net/snmp")) : windowsTcp.read());
        if (base instanceof OperatingSystemMXBean os) {
            var load = nonnegative(os.getCpuLoad());
            long total = os.getTotalMemorySize(), free = os.getFreeMemorySize();
            host.put("cpuPct", load == null ? null : load * 100);
            host.put("memTotalMb", mb(total));
            host.put("memUsedMb", total > 0 && free >= 0 ? mb(total - free) : null);
            host.put("memPct", total > 0 && free >= 0 ? 100.0 * (total - free) / total : null);
        }
        if (base instanceof UnixOperatingSystemMXBean unix) {
            host.put("fdUsed",unix.getOpenFileDescriptorCount());
            host.put("fdMax",unix.getMaxFileDescriptorCount());
        }
        long[] net = networkBytes();
        if (elapsed > 0 && net != null && previousNetwork != null) {
            for (int i=0; i<2; i++) {
                long delta = net[i] - previousNetwork[i];
                host.put(i == 0 ? "netInMbps" : "netOutMbps", delta < 0 ? null : delta * .008 / elapsed);
            }
        }
        previousNetwork = net;
        return host;
    }

    private Map<String,Object> jvmMetrics(long elapsed) {
        var mem = ManagementFactory.getMemoryMXBean();
        var heap = mem.getHeapMemoryUsage();
        var pools = new LinkedHashMap<String,Object>();
        var named = new LinkedHashMap<String,Object>();
        long codeUsed = 0, codeCommitted = 0, codeMax = 0;
        for (var pool : ManagementFactory.getMemoryPoolMXBeans()) {
            var usage = pool.getUsage();
            if (usage == null) continue;
            String name = pool.getName();
            var row = memory(usage.getUsed(),usage.getCommitted(),usage.getMax());
            row.put("type",pool.getType() == MemoryType.HEAP ? "Heap" : "Non-Heap");
            named.put(name,row);
            if (name.startsWith("CodeHeap") || name.equals("Code Cache")) {
                codeUsed += usage.getUsed();
                codeCommitted += usage.getCommitted();
                codeMax = codeMax < 0 || usage.getMax() < 0 ? -1 : codeMax + usage.getMax();
                pools.put("codeCache",memory(codeUsed,codeCommitted,codeMax));
            } else if (name.contains("Eden")) pools.put("eden",row);
            else if (name.contains("Survivor")) pools.put("survivor",row);
            else if (name.contains("Old Gen") || name.contains("Tenured Gen")) pools.put("oldGen",row);
            else if (name.equals("Metaspace")) pools.put("metaspace",row);
            else if (name.equals("Compressed Class Space")) pools.put("compressedClass",row);
        }
        var buffers = new LinkedHashMap<String,Object>();
        for (var buffer : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            buffers.put(buffer.getName(), fields("usedMb",mb(buffer.getMemoryUsed()),"capacityMb",mb(buffer.getTotalCapacity()),"count",buffer.getCount()));
        }
        return fields("version",System.getProperty("java.vm.name") + " " + System.getProperty("java.version"),
            "heapUsedMb",mb(heap.getUsed()),"heapCommittedMb",mb(heap.getCommitted()),"heapMaxMb",mb(heap.getMax()),
            "nonHeapUsedMb",mb(mem.getNonHeapMemoryUsage().getUsed()),"pools",pools,"namedPools",named,"offHeap",buffers,
            "threads",threads(),"gc",gc(elapsed));
    }

    private static Map<String,Object> threads() {
        var bean = ManagementFactory.getThreadMXBean();
        var states = new EnumMap<Thread.State,Integer>(Thread.State.class);
        for (var info : bean.getThreadInfo(bean.getAllThreadIds(),0)) {
            if (info != null) states.merge(info.getThreadState(),1,Integer::sum);
        }
        long[] deadlocked = bean.isSynchronizerUsageSupported() ? bean.findDeadlockedThreads() : bean.findMonitorDeadlockedThreads();
        return fields("live",bean.getThreadCount(),"daemon",bean.getDaemonThreadCount(),"peak",bean.getPeakThreadCount(),
            "deadlocked",deadlocked == null ? 0 : deadlocked.length,"states",fields("runnable",states.getOrDefault(Thread.State.RUNNABLE,0),
            "waiting",states.getOrDefault(Thread.State.WAITING,0),"timedWaiting",states.getOrDefault(Thread.State.TIMED_WAITING,0),
            "blocked",states.getOrDefault(Thread.State.BLOCKED,0)));
    }

    private Map<String,Object> gc(long elapsed) {
        long sum = 0;
        boolean available = false;
        var result = new LinkedHashMap<String,Object>();
        var named = new LinkedHashMap<String,Object>();
        for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long count = gc.getCollectionCount(), millis = gc.getCollectionTime();
            named.put(gc.getName(), fields("count",count < 0 ? null : count,"timeMs",millis < 0 ? null : millis));
            if (millis >= 0) { sum += millis; available = true; }
            var generation = GcPauses.generation(gc.getName());
            if (generation == null) continue;
            if (count >= 0) result.merge(generation + "Count",count,(a,b) -> (Long)a + (Long)b);
            if (millis >= 0) result.merge(generation + "TimeMs",millis,(a,b) -> (Long)a + (Long)b);
        }
        result.put("collectors",named);
        result.put("overheadPct",available && elapsed > 0 ? 100.0 * (sum - previousGcMillis) / elapsed : null);
        result.put("youngPauseP99Ms",pauses.youngP99());
        previousGcMillis = sum;
        return result;
    }

    public void close() {
        pauses.close();
        if (windowsTcp != null) windowsTcp.close();
    }

    /** Linux Tcp.CurrEstab counts ESTABLISHED and CLOSE_WAIT sockets across IPv4 and IPv6 in this netns. */
    static Long activeTcp(Path counters) {
        if (!Files.isReadable(counters)) return null;
        try (var reader = Files.newBufferedReader(counters)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("Tcp:")) continue;
                var header = new StringTokenizer(line);
                String data = reader.readLine();
                if (data == null || !data.startsWith("Tcp:")) return null;
                var values = new StringTokenizer(data);
                while (header.hasMoreTokens() && values.hasMoreTokens()) {
                    String field = header.nextToken(), value = values.nextToken();
                    if (field.equals("CurrEstab")) {
                        long count = Long.parseLong(value);
                        return count >= 0 ? count : null;
                    }
                }
                return null;
            }
        } catch (IOException | NumberFormatException unavailable) { return null; }
        return null;
    }

    private static long[] networkBytes() {
        var path = Path.of("/proc/net/dev");
        if (!Files.isReadable(path)) return null;
        long[] totals = new long[2];
        try (var reader = Files.newBufferedReader(path)) {
            String line;
            while ((line=reader.readLine()) != null) {
                int colon = line.indexOf(':');
                if (colon < 0 || line.substring(0,colon).trim().equals("lo")) continue;
                var fields = new StringTokenizer(line.substring(colon+1));
                if (fields.countTokens() < 9) return null;
                totals[0] += Long.parseLong(fields.nextToken());
                for (int i=0; i<7; i++) fields.nextToken();
                totals[1] += Long.parseLong(fields.nextToken());
            }
            return totals;
        } catch (IOException | NumberFormatException ignored) { return null; }
    }

    private static String networkScope() {
        try {
            String boot = Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).trim();
            String namespace = Files.readSymbolicLink(Path.of("/proc/self/ns/net")).toString();
            return UUID.nameUUIDFromBytes((boot + namespace).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        } catch (IOException | UnsupportedOperationException unavailable) {
            return WindowsTcpCounter.isWindows() ? "windows:" + HOST : null;
        }
    }

    private static String hostname() {
        String value = System.getenv("HOSTNAME");
        if (value == null || value.isBlank()) value = System.getenv("COMPUTERNAME");
        if (value != null && !value.isBlank()) return value;
        try { return InetAddress.getLocalHost().getHostName(); }
        catch (java.net.UnknownHostException unavailable) { return "local"; }
    }

    private static Map<String,Object> memory(long used,long committed,long max) {
        return fields("usedMb",mb(used),"committedMb",mb(committed),"maxMb",mb(max));
    }

    private static Double mb(long value) { return value < 0 ? null : Math.round(value / 10485.76) / 100.0; }
    private static Double nonnegative(double value) { return value >= 0 && Double.isFinite(value) ? value : null; }
}
