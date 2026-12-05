package io.github.ohyusu.longo.api.tool;

/**
 * Execution fact communicated exceptionally by a tool binding.
 */
public enum ToolFailureKind {
    /**
     * The attempt is known not to have completed successfully.
     */
    KNOWN_FAILURE,
    /**
     * Whether the external effect occurred cannot be proven.
     */
    UNKNOWN
}
