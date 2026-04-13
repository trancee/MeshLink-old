package io.meshlink.sample

/** ANSI escape sequence constants for terminal rendering. */
internal object Ansi {
    private const val ESC = "\u001B"
    const val RESET = "$ESC[0m"
    const val BOLD = "$ESC[1m"
    const val DIM = "$ESC[2m"
    const val UNDERLINE = "$ESC[4m"

    const val RED = "$ESC[31m"
    const val GREEN = "$ESC[32m"
    const val YELLOW = "$ESC[33m"
    const val BLUE = "$ESC[34m"
    const val MAGENTA = "$ESC[35m"
    const val CYAN = "$ESC[36m"
    const val WHITE = "$ESC[37m"
    const val BRIGHT_BLACK = "$ESC[90m"
    const val BRIGHT_RED = "$ESC[91m"
    const val BRIGHT_YELLOW = "$ESC[93m"
    const val BRIGHT_CYAN = "$ESC[96m"
    const val BRIGHT_WHITE = "$ESC[97m"

    const val BG_BLUE = "$ESC[44m"

    const val CLEAR_SCREEN = "$ESC[2J$ESC[H"
}

/** Format a ByteArray as lowercase hex. */
internal fun ByteArray.toHex(): String = joinToString("") {
    val v = it.toInt() and 0xFF
    val hi = "0123456789abcdef"[v shr 4]
    val lo = "0123456789abcdef"[v and 0x0F]
    "$hi$lo"
}

/** Parse a hex string to ByteArray, or null if invalid. */
internal fun hexToBytes(hex: String): ByteArray? {
    if (hex.length % 2 != 0) return null
    return try {
        ByteArray(hex.length / 2) { i ->
            val hi = hexCharToInt(hex[i * 2])
            val lo = hexCharToInt(hex[i * 2 + 1])
            if (hi == -1 || lo == -1) return null
            ((hi shl 4) or lo).toByte()
        }
    } catch (_: Exception) {
        null
    }
}

private fun hexCharToInt(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

/** Zero-pad a Long to at least 2 digits. */
internal fun Long.pad2(): String {
    val s = this.toString()
    return if (s.length < 2) "0$s" else s
}

/**
 * Pad a string to a visual width, ignoring ANSI escape sequences
 * that don't consume screen columns.
 */
internal fun String.padVisual(width: Int): String {
    val visible = this.replace(Regex("\u001B\\[[0-9;]*m"), "")
    val pad = (width - visible.length).coerceAtLeast(0)
    return this + " ".repeat(pad)
}

/**
 * Simple double formatting for Kotlin/Native (no String.format available).
 * Supports patterns like "%.2f" and "%.4f".
 */
internal fun String.formatDouble(value: Double): String {
    val decimalPlaces = Regex("%(\\d+)?\\.(\\d+)f").find(this)?.groupValues?.get(2)?.toIntOrNull() ?: 2
    return formatDecimal(value, decimalPlaces)
}

private fun formatDecimal(value: Double, decimals: Int): String {
    val factor = pow10(decimals)
    val rounded = (value * factor + 0.5).toLong()
    val intPart = rounded / factor
    val fracPart = rounded % factor
    val fracStr = fracPart.toString().padStart(decimals, '0')
    return "$intPart.$fracStr"
}

private fun pow10(n: Int): Long {
    var result = 1L
    repeat(n) { result *= 10 }
    return result
}

/** Render a colored progress bar with percentage label. */
internal fun progressBar(percent: Int, width: Int): String {
    val clamped = percent.coerceIn(0, 100)
    val filled = (clamped * width) / 100
    val empty = width - filled
    val barColor = when {
        clamped >= 90 -> Ansi.RED
        clamped >= 70 -> Ansi.YELLOW
        else -> Ansi.GREEN
    }
    return "$barColor${"█".repeat(filled)}${Ansi.BRIGHT_BLACK}${"░".repeat(empty)}${Ansi.RESET} ${clamped}%"
}
