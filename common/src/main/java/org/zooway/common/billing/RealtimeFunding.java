package org.zooway.common.billing;

import java.time.Instant;
import java.util.UUID;

/** Gateway establishes one wallet session. Protocol arms numbered turns before enabling generation. */
public record RealtimeFunding(UUID team, UUID key, String requestId, String attemptId, String model,
                              String endpoint, Instant startedAt, UUID rateBoot) {
    public RealtimeFunding(UUID team, UUID key, String requestId, String attemptId, String model, String endpoint, Instant startedAt) {
        this(team,key,requestId,attemptId,model,endpoint,startedAt,null);
    }
    public RealtimeFunding withRateBoot(UUID boot) { return new RealtimeFunding(team,key,requestId,attemptId,model,endpoint,startedAt,boot); }
    public static final String API = "dashscope-realtime";
    public record Limits(int pendingAudioSeconds, int sessionAudioSeconds, int maxRounds) {
        public Limits {
            if (pendingAudioSeconds <= 0 || sessionAudioSeconds < pendingAudioSeconds || maxRounds <= 0)
                throw new IllegalArgumentException("Invalid Realtime funding limits");
        }
    }
    public static final long MAX_INPUT = 245760, MAX_OUTPUT = 16384;

    public static boolean supportsModel(String model) {
        return "qwen-audio-3.1-realtime-plus".equals(model) || "qwen-audio-3.1-realtime-flash".equals(model);
    }

    public String holdId(int round) {
        return holdId(UUID.fromString(attemptId), round);
    }

    public static String holdId(UUID attempt, int round) {
        return "rt-" + attempt + "-" + round;
    }
}
