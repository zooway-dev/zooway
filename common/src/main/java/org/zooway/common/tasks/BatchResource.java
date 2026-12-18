package org.zooway.common.tasks;

import org.zooway.common.media.MediaSubmission;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** A batch, file or asynchronous media task owned by one team and pinned to its original endpoint. */
public record BatchResource(String id, String kind, String endpointId, String publicModel, String upstreamId,
                            String purpose, String inputFileId, long createdAt, MediaSubmission mediaSubmission, Long fileTokenBound) {
    public BatchResource(String id,String kind,String endpointId,String publicModel,String upstreamId,String purpose,String inputFileId,
                         long createdAt,MediaSubmission mediaSubmission) {
        this(id,kind,endpointId,publicModel,upstreamId,purpose,inputFileId,createdAt,mediaSubmission,null);
    }
    public BatchResource withFileTokenBound(Long bound) {
        return new BatchResource(id,kind,endpointId,publicModel,upstreamId,purpose,inputFileId,createdAt,mediaSubmission,bound);
    }
    public BatchResource(String id, String kind, String endpointId, String publicModel, String upstreamId,
                         String purpose, String inputFileId, long createdAt) {
        this(id, kind, endpointId, publicModel, upstreamId, purpose, inputFileId, createdAt, null);
    }

    public static String prefix(String kind) {
        return switch (kind) {
            case "file" -> "file-";
            case "batch" -> "batch_";
            case "media" -> "task_";
            default -> throw new IllegalArgumentException("Unknown resource kind");
        };
    }

    /** Public responses and the team's resource index use the same opaque identifier. */
    public static String publicId(String owner, String kind, String endpointId, String upstreamId) {
        var binding = String.join("\u0000", owner, kind, endpointId, upstreamId);
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(binding.getBytes(StandardCharsets.UTF_8));
            return prefix(kind) + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
