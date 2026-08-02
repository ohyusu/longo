package com.alibaba.compileflow.agent.api.model;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Map;

/** Incremental provider event emitted before the final ModelResponse commits. */
public sealed interface ModelStreamEvent
        permits ModelStreamEvent.OutputTextDelta,
        ModelStreamEvent.ToolCallDelta,
        ModelStreamEvent.ProviderEvent {

    record OutputTextDelta(String text) implements ModelStreamEvent {
        public OutputTextDelta {
            text = AgentApiValues.requireContent(text, "text", 8_192);
            if (text.isEmpty()) {
                throw new IllegalArgumentException("text delta must not be empty");
            }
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
    record ToolCallDelta(
            int index,
            String callId,
            String toolName,
            String argumentsDelta,
            boolean complete) implements ModelStreamEvent {

        public ToolCallDelta {
            if (index < 0) {
                throw new IllegalArgumentException(
                        "tool call index must not be negative");
            }
            callId = AgentApiValues.requireContent(callId, "callId", 160);
            toolName = AgentApiValues.requireContent(
                    toolName, "toolName", 128);
            argumentsDelta = AgentApiValues.requireContent(
                    argumentsDelta, "argumentsDelta", 8_192);
            if (callId.isEmpty() && toolName.isEmpty()
                    && argumentsDelta.isEmpty()) {
                throw new IllegalArgumentException(
                        "tool call delta must contain observable data");
            }
            if (complete && (callId.isBlank() || toolName.isBlank())) {
                throw new IllegalArgumentException(
                        "complete tool call deltas require callId and toolName");
            }
        }
    }

    /**
     * Bounded adapter-specific progress, including optional provider reasoning
     * summaries or redacted reasoning state. Adapters must not expose hidden
     * chain-of-thought that the Provider does not designate for applications;
     * use a namespaced code and bounded attributes instead. The Runtime treats
     * this event as observation only and never as an execution command.
     */
    record ProviderEvent(
            String code,
            Map<String, String> attributes) implements ModelStreamEvent {
        public ProviderEvent {
            code = AgentApiValues.requireText(code, "code", 128);
            attributes = AgentApiValues.immutableStringMap(
                    attributes,
                    "attributes",
                    127,
                    256,
                    8_192,
                    65_000);
        }
    }
}
