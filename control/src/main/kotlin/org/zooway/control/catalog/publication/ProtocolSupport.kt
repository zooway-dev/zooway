package org.zooway.control.catalog.publication

internal data class ProtocolSupport(val protocol: String, val mode: String, val conversions: List<ConversionSupport>)
internal data class ConversionSupport(val outboundProtocol: String, val limitations: List<String>)
