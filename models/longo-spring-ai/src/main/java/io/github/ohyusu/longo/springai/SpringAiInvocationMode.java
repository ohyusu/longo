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
     * before producing portable {@code AssistantMessage.ToolCall} values.
     * Spring AI 2.1 OpenAI passes the recorded same-chunk and interleaved
     * parallel ToolCall cases. This does not qualify every provider or stream;
     * use recorded and live conformance evidence for the configured model.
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
