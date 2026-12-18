package org.zooway.common.media

val finalMediaStatuses = setOf("SUCCEEDED", "FAILED", "CANCELED")

fun validMediaId(value: String): Boolean = value.length in 1..256 && value.all {
    it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-'
}
