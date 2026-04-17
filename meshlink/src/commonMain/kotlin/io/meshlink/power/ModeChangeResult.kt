package io.meshlink.power

/** Result of a power mode transition attempt. */
internal sealed interface ModeChangeResult {
    /** The power mode was already at the requested level. */
    data object Unchanged : ModeChangeResult

    /** The power mode transitioned from [oldMode] to [newMode]. */
    data class Changed(val oldMode: PowerMode, val newMode: PowerMode) : ModeChangeResult
}
