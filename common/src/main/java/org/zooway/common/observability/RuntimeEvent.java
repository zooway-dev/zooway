package org.zooway.common.observability;

import java.time.Instant;
import java.util.LinkedHashMap;

/** Flat JSONL envelope shared by the runtime event producers and readers. */
public final class RuntimeEvent extends LinkedHashMap<String, Object> {
    private static final long serialVersionUID = 1L;

    public RuntimeEvent(String service, String event, Instant timestamp, String requestId, String attemptId) {
        put("schemaVersion", 2);
        put("event", event);
        put("timestamp", timestamp.toString());
        put("service", service);
        put("requestId", requestId);
        put("attemptId", attemptId);
    }
}
