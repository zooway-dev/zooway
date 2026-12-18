package org.zooway.control.publishing

import java.time.LocalDate
import java.util.UUID

internal data class Announcement(val title: String, val content: String, val level: String, val scope: String,
                                 val active: Boolean, val id: UUID? = null)

internal data class Release(val date: LocalDate, val version: String, val category: String, val title: String,
                           val summary: String, val models: List<String> = emptyList(), val highlights: List<String> = emptyList(),
                           val published: Boolean, val id: UUID? = null)

internal val releaseCategories = setOf("model","feature","protocol","pricing","deprecation")
