package org.zooway.common.catalog;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** Synchronous vector, ranking and speech operations offered by a published endpoint. */
public enum InferenceApi {
    EMBEDDINGS("openai-embeddings", "/embeddings"),
    RERANK("cohere-rerank", "/rerank"),
    SPEECH("openai-audio-speech", "/audio/speech"),
    TRANSCRIPTIONS("openai-audio-transcriptions", "/audio/transcriptions"),
    TRANSLATIONS("openai-audio-translations", "/audio/translations");

    public static final Set<String> IDS = Arrays.stream(values()).map(api -> api.id).collect(Collectors.toUnmodifiableSet());
    public final String id;
    public final String resource;
    public final String path;

    InferenceApi(String id, String resource) {
        this.id = id;
        this.resource = resource;
        this.path = "/v1" + resource;
    }

    public boolean acceptsFile() { return this == TRANSCRIPTIONS || this == TRANSLATIONS; }

    public static boolean recognizes(String id) { return id != null && IDS.contains(id); }
}
