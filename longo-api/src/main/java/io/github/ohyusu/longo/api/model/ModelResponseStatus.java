package io.github.ohyusu.longo.api.model;

import java.util.Locale;

/**
 * Provider-neutral classification of one terminal model response.
 *
 * <p>Only {@link #COMPLETE} may drive Tool dispatch or final admission.
 * Provider adapters must retain the raw finish reason separately and map any
 * value they do not understand to {@link #UNKNOWN}.
 */
public enum ModelResponseStatus {
    /**
     * The provider proved that the terminal response is complete.
     */
    COMPLETE,
    /**
     * The response stopped at an output or context limit.
     */
    INCOMPLETE,
    /**
     * The provider deliberately rejected or blocked the response.
     */
    REJECTED,
    /**
     * The adapter cannot prove the terminal response semantics.
     */
    UNKNOWN;
    /**
     * Conservatively maps common cross-provider finish reasons.
     *
     * <p>Provider adapters should prefer an explicit protocol mapping. This
     * helper exists for simple adapters; it
     * never treats an unrecognized value as complete.
     *
     * @param finishReason raw bounded provider finish reason
     * @return closed provider-neutral status
     */
    public static ModelResponseStatus fromFinishReason(String finishReason) {
        if (finishReason == null || finishReason.isBlank()) {
            return UNKNOWN;
        }
        String normalized = finishReason.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return switch (normalized) {
            case "stop", "tool_calls", "tool_use", "end_turn" -> COMPLETE;
            case "length", "max_tokens", "max_output_tokens", "max_output_size", "context_length" -> INCOMPLETE;
            case "content_filter", "safety", "refusal", "recitation", "malformed_function_call", "unexpected_tool_call" -> REJECTED;
            default -> UNKNOWN;
        };
    }
}
