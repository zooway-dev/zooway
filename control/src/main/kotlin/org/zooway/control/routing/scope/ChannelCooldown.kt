package org.zooway.control.routing.scope

import org.zooway.common.routing.ChannelRouting.Cause

internal data class ChannelCooldown(val cause: Cause, val scope: String, val epoch: Long, val until: Long, val strikes: Int)
