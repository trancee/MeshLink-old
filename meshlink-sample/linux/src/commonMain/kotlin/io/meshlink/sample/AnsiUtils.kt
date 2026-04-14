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
    const val BRIGHT_BLACK = "$ESC[90m"
    const val BRIGHT_RED = "$ESC[91m"
    const val BRIGHT_YELLOW = "$ESC[93m"
    const val BRIGHT_CYAN = "$ESC[96m"
    const val BRIGHT_WHITE = "$ESC[97m"

    const val BG_BLUE = "$ESC[44m"

    const val CLEAR_SCREEN = "$ESC[2J$ESC[H"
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
