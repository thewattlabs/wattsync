package wattsync.app

import kotlin.math.roundToLong

private val byteUnits = listOf("KiB", "MiB", "GiB", "TiB")

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    var value = bytes.toDouble() / 1024.0
    var unit = 0
    while (value >= 1024.0 && unit < byteUnits.lastIndex) {
        value /= 1024.0
        unit++
    }
    val tenths = (value * 10.0).roundToLong()
    return "${tenths / 10}.${tenths % 10} ${byteUnits[unit]}"
}
