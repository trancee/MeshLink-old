package io.meshlink.power

sealed interface ModeChangeResult {
    data object Unchanged : ModeChangeResult
    data class Changed(val oldMode: PowerMode, val newMode: PowerMode) : ModeChangeResult
}
