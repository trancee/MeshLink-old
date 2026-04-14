package io.meshlink.sample

/** Format a ByteArray as lowercase hex string. */
fun ByteArray.toHex(): String = joinToString("") {
    val v = it.toInt() and 0xFF
    val hi = HEX_CHARS[v shr 4]
    val lo = HEX_CHARS[v and 0x0F]
    "$hi$lo"
}

private const val HEX_CHARS = "0123456789abcdef"

/** Parse a hex string to ByteArray, or null if invalid. */
fun String.hexToBytes(): ByteArray? {
    if (length % 2 != 0) return null
    return try {
        ByteArray(length / 2) { i ->
            val hi = hexCharToInt(this[i * 2])
            val lo = hexCharToInt(this[i * 2 + 1])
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

/** Format a byte count as human-readable string (e.g. "1.5 KB"). */
fun formatBytes(bytes: Int): String = when {
    bytes >= 1_048_576 -> "${formatDecimal(bytes / 1_048_576.0, 1)} MB"
    bytes >= 1_024 -> "${formatDecimal(bytes / 1_024.0, 1)} KB"
    else -> "$bytes B"
}

/** Zero-pad a Long to at least 2 digits. */
fun Long.pad2(): String {
    val s = this.toString()
    return if (s.length < 2) "0$s" else s
}

/**
 * Pad a string to a visual width, ignoring ANSI escape sequences
 * that don't consume screen columns.
 */
fun String.padVisual(width: Int): String {
    val visible = this.replace(Regex("\u001B\\[[0-9;]*m"), "")
    val pad = (width - visible.length).coerceAtLeast(0)
    return this + " ".repeat(pad)
}

/**
 * Simple double formatting for Kotlin/Native (no String.format available).
 * Supports patterns like "%.2f" and "%.4f".
 */
fun String.formatDouble(value: Double): String {
    val decimalPlaces = Regex("%(\\d+)?\\.(\\d+)f").find(this)
        ?.groupValues?.get(2)?.toIntOrNull() ?: 2
    return formatDecimal(value, decimalPlaces)
}

/** Format a double to a fixed number of decimal places. */
fun formatDecimal(value: Double, decimals: Int): String {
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

/**
 * File envelope format (sample-app convention, not a library protocol):
 * [2B magic "FL" LE][2B name_length LE][name UTF-8][file bytes]
 */
private const val FILE_ENVELOPE_MAGIC = 0x464C // "FL"

/** Wrap a file name and bytes into the sample-app file envelope format. */
fun buildFileEnvelope(fileName: String, fileBytes: ByteArray): ByteArray {
    val nameBytes = fileName.encodeToByteArray()
    val envelope = ByteArray(4 + nameBytes.size + fileBytes.size)
    envelope[0] = (FILE_ENVELOPE_MAGIC and 0xFF).toByte()
    envelope[1] = (FILE_ENVELOPE_MAGIC shr 8).toByte()
    envelope[2] = (nameBytes.size and 0xFF).toByte()
    envelope[3] = (nameBytes.size shr 8).toByte()
    nameBytes.copyInto(envelope, 4)
    fileBytes.copyInto(envelope, 4 + nameBytes.size)
    return envelope
}

/** Parse a file envelope, returning (fileName, fileBytes) or null if not a valid envelope. */
fun parseFileEnvelope(payload: ByteArray): Pair<String, ByteArray>? {
    if (payload.size < 4) return null
    val magic = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
    if (magic != FILE_ENVELOPE_MAGIC) return null
    val nameLen = (payload[2].toInt() and 0xFF) or ((payload[3].toInt() and 0xFF) shl 8)
    if (payload.size < 4 + nameLen) return null
    val fileName = payload.copyOfRange(4, 4 + nameLen).decodeToString()
    val fileBytes = payload.copyOfRange(4 + nameLen, payload.size)
    return Pair(fileName, fileBytes)
}
