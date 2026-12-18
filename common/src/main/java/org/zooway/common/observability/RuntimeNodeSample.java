package org.zooway.common.observability;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One observation from a physical JVM. Embedded applications share the boot ID and the sample. */
public record RuntimeNodeSample(UUID bootId, Instant sampledAt, List<String> modules, Map<String, Object> data) {
    public static final int MAX_BATCH_SIZE = 16;
    public static final int MAX_SAMPLE_BYTES = 128 * 1024;
}
