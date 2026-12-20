package org.zooway.control.config.site

import org.zooway.common.i18n.uiText
import org.zooway.control.http.badInput
import java.util.Base64
import java.util.HexFormat

internal data class SupportChannel(
    val name: String = "", val note: String = "", val imageUrl: String = "",
    val linkUrl: String = "", val guestVisible: Boolean = true,
)

private const val imageBytes = 128 * 1024

internal fun validateSupportChannels(channels: List<SupportChannel?>) {
    if (channels.size > 8) badInput(uiText("site.channels.limit"))
    var bytes = 0
    for (channel in channels) {
        if (channel == null || channel.name.isBlank() || channel.name.length > 32 || channel.note.length > 120 ||
            channel.name.any(Char::isISOControl) || channel.note.any(Char::isISOControl)) badInput(uiText("site.channels.text"))
        if (channel.linkUrl.isNotEmpty()) validateSupportLink(channel.linkUrl)
        bytes += imageSize(channel.imageUrl)
        if (bytes > 512 * 1024) badInput(uiText("site.channels.size"))
    }
}

// Control never fetches operator URLs. The browser checks the received bytes before displaying them.
private fun imageSize(value: String): Int {
    if (value.isEmpty()) return 0
    fun invalid(): Nothing = badInput(uiText("site.channels.image"))
    if (!value.startsWith("data:")) {
        val path = validateSiteUrl(value).path.lowercase()
        if (path.endsWith(".svg") || path.endsWith(".svgz")) invalid()
        return 0
    }
    val prefix = value.substringBefore(',')
    if (prefix !in setOf("data:image/png;base64", "data:image/jpeg;base64", "data:image/webp;base64")) invalid()
    if (value.length - prefix.length - 1 > (imageBytes + 2) / 3 * 4) badInput(uiText("site.channels.size"))
    val bytes = try { Base64.getDecoder().decode(value.substringAfter(',', "")) } catch (_: IllegalArgumentException) { invalid() }
    if (bytes.size > imageBytes) badInput(uiText("site.channels.size"))
    if (bytes.size < 20) invalid()
    val header = HexFormat.of().formatHex(bytes, 0, 16)
    val matches = when (prefix) {
        "data:image/png;base64" -> header == "89504e470d0a1a0a0000000d49484452" &&
            HexFormat.of().formatHex(bytes, bytes.size - 8, bytes.size) == "49454e44ae426082"
        "data:image/jpeg;base64" -> header.startsWith("ffd8ff") &&
            bytes[bytes.size - 2] == 0xff.toByte() && bytes.last() == 0xd9.toByte()
        else -> header.startsWith("52494646") && header.substring(16, 30) == "57454250565038" &&
            header.takeLast(2) in setOf("20", "4c", "58")
    }
    if (!matches) invalid()
    return bytes.size
}
