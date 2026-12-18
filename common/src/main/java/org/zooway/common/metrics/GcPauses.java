package org.zooway.common.metrics;

import com.sun.management.GarbageCollectionNotificationInfo;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.ListenerNotFoundException;
import javax.management.openmbean.CompositeData;

/** At most 4096 recent young GC notifications. An incomplete thirty-minute window has no percentile. */
final class GcPauses {
    private record Pause(long at, long millis) {}
    private final AtomicReferenceArray<Pause> samples = new AtomicReferenceArray<>(4096);
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicLong lastEvicted = new AtomicLong();
    private final List<NotificationEmitter> sources = new ArrayList<>();
    private final NotificationListener listener = (notification, ignored) -> {
        if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) return;
        if (!(notification.getUserData() instanceof CompositeData data)) return;
        var info = GarbageCollectionNotificationInfo.from(data);
        int i = Math.floorMod(sequence.getAndIncrement(),samples.length());
        var old = samples.getAndSet(i,new Pause(notification.getTimeStamp(),info.getGcInfo().getDuration()));
        if (old != null) lastEvicted.accumulateAndGet(old.at(),Math::max);
    };

    GcPauses() {
        for (var bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (!"young".equals(generation(bean.getName())) || !(bean instanceof NotificationEmitter emitter)) continue;
            emitter.addNotificationListener(listener,null,null);
            sources.add(emitter);
        }
    }

    static String generation(String name) {
        if (name.contains("Young") || name.contains("Scavenge") || name.equals("Copy") || name.equals("ParNew")) return "young";
        if (name.contains("Old") || name.contains("MarkSweep")) return "old";
        return null;
    }

    Long youngP99() {
        long cutoff = System.currentTimeMillis() - 30 * 60_000L;
        if (lastEvicted.get() >= cutoff || sources.isEmpty()) return null;
        int length = (int)Math.min(sequence.get(),samples.length());
        long[] durations = new long[length];
        int count = 0;
        for (int i=0; i<length; i++) {
            Pause sample = samples.get(i);
            if (sample != null && sample.at() >= cutoff) durations[count++] = sample.millis();
        }
        if (count == 0) return null;
        Arrays.sort(durations,0,count);
        return durations[(int)Math.ceil(count * .99)-1];
    }

    void close() {
        for (var emitter : sources) {
            try { emitter.removeNotificationListener(listener); }
            catch (ListenerNotFoundException ignored) { }
        }
    }
}
