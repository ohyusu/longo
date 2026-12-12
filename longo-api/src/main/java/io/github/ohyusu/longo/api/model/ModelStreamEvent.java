package io.github.ohyusu.longo.api.model;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Map;

/**
 * Incremental provider event emitted before the final ModelResponse commits.
 */
public sealed interface ModelStreamEvent
        permits ModelStreamEvent.OutputTextDelta, ModelStreamEvent.ToolCallDelta, ModelStreamEvent.ProviderEvent {
    /**
     * A non-empty fragment of user-visible assistant output.
     *
     * @param text the fragment exactly as emitted by the provider
     */
    record OutputTextDelta(String text) implements ModelStreamEvent {
        /**
         * Validates and bounds one output fragment.
         *
         * @param text the fragment exactly as emitted by the provider
         */
        public OutputTextDelta {
            text = ApiValues.requireContent(text, "text", 8_192);
            if (text.isEmpty()) {
                throw new IllegalArgumentException("text delta must not be empty");
            }
        }

        @Override
        public final String toString() {
            return "OutputTextDelta[characters=" + text.length() + "]";
        }
    }

    /**
     * Incremental observation of one tool call while a provider response is
     * streaming. The fragment is never an execution command: only tool calls
     * in the terminal {@link ModelResponse} are authoritative and executable.
     *
     * <p>Providers that expose partial function arguments may emit multiple
     * events with the same index. Providers that only expose assembled calls
     * may emit one event with {@code complete=true}. IDs and names may be empty
     * until the provider reveals them.
     *
     * @param index zero-based tool-call position in the assistant response
     * @param callId provider tool-call ID, or empty while unavailable
     * @param toolName provider tool name, or empty while unavailable
     * @param argumentsDelta raw JSON argument fragment, possibly empty
     * @param complete whether this observation completes the streamed call
     */
    record ToolCallDelta(int index, String callId, String toolName, String argumentsDelta, boolean complete)
            implements ModelStreamEvent {
        /**
         * Validates a streamed observation without making it executable.
         *
         * @param index zero-based tool-call position in the assistant response
         * @param callId provider tool-call ID, or empty while unavailable
         * @param toolName provider tool name, or empty while unavailable
         * @param argumentsDelta raw JSON argument fragment, possibly empty
         * @param complete whether this observation completes the streamed call
         */
        public ToolCallDelta {
            if (index < 0) {
                throw new IllegalArgumentException("tool call index must not be negative");
            }
            callId = ApiValues.requireContent(callId, "callId", 160);
            toolName = ApiValues.requireContent(toolName, "toolName", 128);
            argumentsDelta = ApiValues.requireContent(argumentsDelta, "argumentsDelta", 8_192);
            if (callId.isEmpty() && toolName.isEmpty() && argumentsDelta.isEmpty()) {
                throw new IllegalArgumentException("tool call delta must contain observable data");
            }
            if (complete && (callId.isBlank() || toolName.isBlank())) {
                throw new IllegalArgumentException("complete tool call deltas require callId and toolName");
            }
        }

        @Override
        public final String toString() {
            return "ToolCallDelta[index=" + index + ", characters=" + argumentsDelta.length() + ", complete=" + complete + "]";
        }
    }

    /**
     * Bounded adapter-specific progress, including optional provider reasoning
     * summaries or redacted reasoning state. Adapters must not expose hidden
     * chain-of-thought that the Provider does not designate for applications;
     * use a namespaced code and bounded attributes instead. The Runtime treats
     * this event as observation only and never as an execution command.
     *
     * @param code stable, adapter-namespaced event code
     * @param attributes bounded scalar evidence safe for application exposure
     */
    record ProviderEvent(String code, Map<String, String> attributes) implements ModelStreamEvent {
        /**
         * Validates the event code and takes an immutable copy of attributes.
         *
         * @param code stable, adapter-namespaced event code
         * @param attributes bounded scalar evidence safe for application exposure
         */
        public ProviderEvent {
            code = ApiValues.requireText(code, "code", 128);
            attributes = ApiValues.immutableStringMap(attributes, "attributes", 127, 256, 8_192, 65_000);
        }

        @Override
        public final String toString() {
            return "ProviderEvent[attributes=" + attributes.size() + "]";
        }
    }
}
