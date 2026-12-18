package org.zooway.common.billing;

/** One due job provided to a Gateway that can reach its original provider endpoint. */
public record BatchMeterJob(String id, String upstreamId, String inputUpstreamId, String endpointId, String publicModel,
                            String requestId) {}
