package org.zooway.common.billing;

import org.zooway.common.media.MediaSubmission;

/** The team and original route needed to poll a submitted image or video task. */
public record MediaMeterJob(String id, String teamId, String upstreamId, String endpointId, String publicModel,
                           MediaSubmission submission) {}
