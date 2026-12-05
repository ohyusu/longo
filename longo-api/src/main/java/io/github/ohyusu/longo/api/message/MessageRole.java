package io.github.ohyusu.longo.api.message;

/**
 * Semantic role of a message in the agent context.
 */
public enum MessageRole {
    /**
     * Runtime-owned behavioral instructions.
     */
    SYSTEM,
    /**
     * Host-supplied contextual data, never runtime-owned instructions.
     */
    CONTEXT,
    /**
     * User input.
     */
    USER,
    /**
     * Provider-produced assistant content or tool proposals.
     */
    ASSISTANT,
    /**
     * Result correlated to a preceding assistant tool call.
     */
    TOOL
}
