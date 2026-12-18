package org.zooway.common.observability;

import java.util.Map;

/** Identifies one upstream attempt within a gateway request. */
public record AttemptRef(String requestId, String attemptId) {
    private static final boolean[] ALLOWED = new boolean[128];
    static {
        for (char ch : "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._:-".toCharArray()) {
            ALLOWED[ch] = true;
        }
    }

    public static boolean validId(String id) {
        if (id == null || id.isEmpty() || id.length() > 128) return false;
        for (int i = 0; i < id.length(); i++) {
            char ch = id.charAt(i);
            if (ch >= ALLOWED.length || !ALLOWED[ch]) return false;
        }
        return true;
    }

    public Map<String, String> logFields() {
        return Map.of("requestId", requestId, "attemptId", attemptId);
    }
}
