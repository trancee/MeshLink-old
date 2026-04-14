package io.meshlink.sample

/** Result of executing a [MeshCommand] — transient feedback for the UI. */
sealed interface CommandResult {
    /** Command succeeded with a human-readable summary. */
    data class Success(val message: String) : CommandResult

    /** Command failed with a human-readable error. */
    data class Error(val message: String) : CommandResult

    /** Command produced structured data for display (e.g. peer table, health). */
    data class Data(val label: String, val lines: List<String>) : CommandResult
}
