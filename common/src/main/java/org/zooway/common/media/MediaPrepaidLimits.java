package org.zooway.common.media;

import org.zooway.common.billing.measurement.InferenceMeasure;

/** A signed-off per-task supplier bound. Video seconds include any chargeable reference footage. */
public record MediaPrepaidLimits(Integer maxOutputImages, Integer maxInputImages, Integer maxVideoSeconds,
                                Long maxVideoTokens, Boolean allowVideoInput, String imageSize, String videoResolution,
                                Target target, InferenceMeasure inference, String inferenceMeter) {
    /** The Control catalog identity that supplied the price and bound for this grant. */
    public record Target(String providerId, String providerModel, String outboundModel) {}

    public MediaPrepaidLimits(Integer maxOutputImages, Integer maxInputImages, Integer maxVideoSeconds, Long maxVideoTokens,
                             Boolean allowVideoInput, String imageSize, String videoResolution, Target target) {
        this(maxOutputImages, maxInputImages, maxVideoSeconds, maxVideoTokens, allowVideoInput, imageSize, videoResolution, target, null, null);
    }

    public MediaPrepaidLimits(Integer maxOutputImages, Integer maxInputImages, Integer maxVideoSeconds,
                             Long maxVideoTokens, Boolean allowVideoInput) {
        this(maxOutputImages, maxInputImages, maxVideoSeconds, maxVideoTokens, allowVideoInput, null, null, null);
    }

    public MediaPrepaidLimits(Integer maxOutputImages, Integer maxInputImages, Integer maxVideoSeconds,
                             Long maxVideoTokens, Boolean allowVideoInput, String imageSize, String videoResolution) {
        this(maxOutputImages, maxInputImages, maxVideoSeconds, maxVideoTokens, allowVideoInput, imageSize, videoResolution, null);
    }

    public MediaPrepaidLimits forTarget(String provider, String model, String wireModel) {
        return new MediaPrepaidLimits(maxOutputImages, maxInputImages, maxVideoSeconds, maxVideoTokens, allowVideoInput,
                imageSize, videoResolution, new Target(provider, model, wireModel), inference, inferenceMeter);
    }

    public MediaPrepaidLimits forInference(InferenceMeasure authorized) {
        return new MediaPrepaidLimits(maxOutputImages, maxInputImages, maxVideoSeconds, maxVideoTokens, allowVideoInput,
                imageSize, videoResolution, target, authorized, inferenceMeter);
    }
}
