package io.github.ohyusu.longo.springai;

/**
 * How the adapter invokes the underlying Spring AI {@code ChatModel}.
 *
 * <p>The mode changes transport and observation behavior, not ownership:
 * Longo remains the only tool-loop executor in both modes.
 */
public enum SpringAiInvocationMode {
    /**
     * Consume the provider publisher and emit bounded observation deltas.
     *
     * <p>The configured Spring provider must preserve ToolCall correlation
     * before producing portable {@code AssistantMessage.ToolCall} values. In
     * particular, Spring AI OpenAI 2.0.0 cannot merge multiple parallel tool
     * deltas carried by one chunk; disable provider parallel ToolCalls or use
     * {@link #BLOCKING} with that version. Provider upgrades must pass the
     * recorded and live conformance gates before this restriction is relaxed.
     */
    STREAMING,
    /**
     * Execute the blocking Spring AI call on the configured executor.
     * Complete Provider responses can preserve multiple ToolCalls; cancellation
     * interrupts the actual executor task but cannot prove that a dispatched
     * remote request had no effect.
     */
    BLOCKING
}
