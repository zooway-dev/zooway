package org.zooway.common.tasks;

import java.util.List;

/** A page of known tasks owned by one team in the requested video API. */
public record MediaTaskPage(long total, List<BatchResource> items) {}
