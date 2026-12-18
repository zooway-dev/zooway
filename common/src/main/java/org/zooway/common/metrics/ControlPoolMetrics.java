package org.zooway.common.metrics;

import static org.zooway.common.metrics.MetricFields.fields;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.ObjectName;

public final class ControlPoolMetrics {
    private static final MBeanServer SERVER = ManagementFactory.getPlatformMBeanServer();
    private record Bucket(long epoch, LongAdder refusals) {}
    private static final AtomicReferenceArray<Bucket> GRANT_REFUSALS = new AtomicReferenceArray<>(60);
    private static final int ACQUISITIONS = 2048;
    private static final AtomicLongArray MAIN_ACQUIRE_NANOS = new AtomicLongArray(ACQUISITIONS);
    private static final AtomicLong MAIN_ACQUIRE_INDEX = new AtomicLong();

    private ControlPoolMetrics() {}

    public static void mainConnectionAcquired(long nanos) {
        int index = Math.floorMod(MAIN_ACQUIRE_INDEX.getAndIncrement(), ACQUISITIONS);
        // Zero marks an empty slot; a genuine zero-duration borrow is still a sample.
        MAIN_ACQUIRE_NANOS.set(index, nanos + 1);
    }

    private static void readMainAcquireTime(Map<String,Object> pool) {
        // Only the 15-second sampler copies and sorts; borrowers publish one primitive to a bounded ring.
        long[] recent = new long[ACQUISITIONS];
        int count = 0;
        for (int i = 0; i < ACQUISITIONS; i++) {
            long value = MAIN_ACQUIRE_NANOS.get(i);
            if (value > 0) recent[count++] = value - 1;
        }
        Arrays.sort(recent, 0, count);
        pool.put("acquireSamples", count);
        pool.put("acquireP99Ms", count == 0 ? null : recent[(int)Math.ceil(count * .99)-1] / 1_000_000.0);
    }

    public static void grantBusy() {
        long epoch = System.currentTimeMillis() / 15000;
        int slot = Math.floorMod(epoch,GRANT_REFUSALS.length());
        var counter = GRANT_REFUSALS.get(slot);
        if (counter == null || counter.epoch() != epoch) {
            counter = GRANT_REFUSALS.updateAndGet(slot, previous -> previous != null && previous.epoch() == epoch
                ? previous : new Bucket(epoch,new LongAdder()));
        }
        counter.refusals().increment();
    }

    static Map<String,Object> capture() {
        var grant = hikari("control-provider-concurrency-grants");
        long epoch = System.currentTimeMillis() / 15000;
        long refused = 0;
        for (int i=0; i<GRANT_REFUSALS.length(); i++) {
            var bucket = GRANT_REFUSALS.get(i);
            if (bucket != null && bucket.epoch() > epoch-60 && bucket.epoch() <= epoch) refused += bucket.refusals().sum();
        }
        grant.put("busyRejections15m",refused);
        var main = hikari("control-accounts");
        readMainAcquireTime(main);
        var pools = fields("hikariMain",main,"hikariGrant",grant,"hikariWalletReserve",hikari("control-wallet-reserve"),"servlet",servlet());
        if (attribute("com.zaxxer.hikari:type=PoolConfig (control-reporting)", "MaximumPoolSize") != null) {
            pools.put("hikariReporting", hikari("control-reporting"));
        }
        return pools;
    }

    private static Map<String,Object> hikari(String name) {
        String pool = "com.zaxxer.hikari:type=Pool (" + name + ")";
        String config = "com.zaxxer.hikari:type=PoolConfig (" + name + ")";
        return fields("name",name,"active",attribute(pool,"ActiveConnections"),"idle",attribute(pool,"IdleConnections"),
            "pending",attribute(pool,"ThreadsAwaitingConnection"),"max",attribute(config,"MaximumPoolSize"));
    }

    private static Map<String,Object> servlet() {
        var result = new LinkedHashMap<String,Object>();
        try {
            var pools = SERVER.queryNames(new ObjectName("*:type=ThreadPool,*"),null);
            for (var pool : pools) {
                // The Control JVM has one public connector, or its single private loopback connector when embedded.
                String name = pool.getKeyProperty("name");
                if (name == null || !name.contains("http")) continue;
                String key = pool.toString();
                return fields("container",pool.getDomain(),"currentThreads",attribute(key,"currentThreadCount"),
                    "busyThreads",attribute(key,"currentThreadsBusy"),"maxThreads",attribute(key,"maxThreads"),
                    "queueSize",attribute(key,"currentThreadsQueued"));
            }
        } catch (JMException ignored) { }
        return result;
    }

    private static Object attribute(String name,String attribute) {
        try { return SERVER.getAttribute(new ObjectName(name),attribute); }
        catch (JMException ignored) { return null; }
    }
}
