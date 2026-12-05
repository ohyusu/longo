package io.github.ohyusu.longo.api.message;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Provider-neutral message with ordered content and structural authority facts.
 *
 * <p>Ordinary message content, Tool-result payload, Tool correlation and opaque
 * Provider continuation are separate truths. The Kernel never resolves a
 * resource descriptor or silently projects non-text content.</p>
 */
public final class AgentMessage {
    private static final int MAX_CONTENT_PARTS = 256;
    private static final int MAX_TOOL_CALLS = 4_096;
    private final MessageId id;
    private final MessageRole role;
    private final List<MessageContent> content;
    private final List<ToolCall> toolCalls;
    private final Optional<ToolCallId> inResponseTo;
    private final Optional<ProviderContinuation> providerContinuation;
    private final Optional<ToolResultPayload> toolResultPayload;
    private final Optional<ToolResultFact> toolResult;
    private final Map<String, String> metadata;

    private AgentMessage(Builder builder) {
        id = Objects.requireNonNull(builder.id, "id");
        role = Objects.requireNonNull(builder.role, "role");
        if (builder.content.size() > MAX_CONTENT_PARTS) {
            throw new IllegalArgumentException("content must contain at most 256 parts");
        }
        content = List.copyOf(builder.content);
        if (builder.toolCalls.size() > MAX_TOOL_CALLS) {
            throw new IllegalArgumentException("toolCalls must contain at most 4096 calls");
        }
        toolCalls = List.copyOf(builder.toolCalls);
        inResponseTo = Optional.ofNullable(builder.inResponseTo);
        providerContinuation = Optional.ofNullable(builder.providerContinuation);
        toolResultPayload = Optional.ofNullable(builder.toolResultPayload);
        toolResult = Optional.ofNullable(builder.toolResult);
        metadata = ApiValues.immutableStringMap(builder.metadata, "metadata");
        validateShape();
    }

    /**
     * Creates a growth-safe builder for a message identity and role.
     *
     * @param id stable message identity
     * @param role semantic role
     * @return new builder
     */
    public static Builder builder(MessageId id, MessageRole role) {
        return new Builder(id, role);
    }

    /**
     * {@return stable message identity}
     */
    public MessageId id() {
        return id;
    }

    /**
     * {@return semantic message role}
     */
    public MessageRole role() {
        return role;
    }

    /**
     * {@return immutable ordered ordinary message content}
     */
    public List<MessageContent> content() {
        return content;
    }

    /**
     * Returns text only when every ordinary content part is text.
     *
     * @return concatenated ordered text without inserted separators
     * @throws IllegalStateException when a resource part would be lost or this
     *     is a Tool-result message
     */
    public String requireTextOnly() {
        if (role == MessageRole.TOOL) {
            throw new IllegalStateException("Tool-result text belongs to toolResultPayload");
        }
        StringBuilder text = new StringBuilder();
        for (MessageContent part : content) {
            if (!(part instanceof MessageContent.Text value)) {
                throw new IllegalStateException("Message contains non-text content");
            }
            text.append(value.value());
        }
        return text.toString();
    }

    /**
     * {@return immutable assistant-proposed Tool calls}
     */
    public List<ToolCall> toolCalls() {
        return toolCalls;
    }

    /**
     * {@return Tool call correlated by a Tool-result message}
     */
    public Optional<ToolCallId> inResponseTo() {
        return inResponseTo;
    }

    /**
     * {@return optional opaque Provider continuation for an assistant turn}
     */
    public Optional<ProviderContinuation> providerContinuation() {
        return providerContinuation;
    }

    /**
     * {@return narrow Tool-owned payload present exactly on Tool-result messages}
     */
    public Optional<ToolResultPayload> toolResultPayload() {
        return toolResultPayload;
    }

    /**
     * {@return precise runtime-owned causal facts present exactly on Tool-result messages}
     */
    public Optional<ToolResultFact> toolResult() {
        return toolResult;
    }

    /**
     * {@return immutable bounded message metadata}
     */
    public Map<String, String> metadata() {
        return metadata;
    }

    /**
     * Creates a system instruction message.
     *
     * @param id message identity
     * @param text instruction text
     * @return text-only system message
     */
    public static AgentMessage system(MessageId id, String text) {
        return builder(id, MessageRole.SYSTEM).text(text).build();
    }

    /**
     * Creates a user text input.
     *
     * @param id message identity
     * @param text exact user text
     * @return text-only user message
     */
    public static AgentMessage user(MessageId id, String text) {
        return builder(id, MessageRole.USER).text(text).build();
    }

    /**
     * Creates ordered user content.
     *
     * @param id message identity
     * @param content exact ordered content
     * @return user message
     */
    public static AgentMessage user(MessageId id, List<MessageContent> content) {
        return builder(id, MessageRole.USER).content(content).build();
    }

    /**
     * Creates ephemeral Provider-visible context.
     *
     * @param id message identity
     * @param text context text
     * @param metadata provenance
     * @return context message
     */
    public static AgentMessage context(MessageId id, String text, Map<String, String> metadata) {
        return builder(id, MessageRole.CONTEXT).text(text).metadata(metadata).build();
    }

    /**
     * Creates an assistant text/Tool-call message.
     *
     * @param id message identity
     * @param text assistant text, possibly empty when Tool calls exist
     * @param toolCalls proposed calls
     * @return assistant message
     */
    public static AgentMessage assistant(MessageId id, String text, List<ToolCall> toolCalls) {
        return builder(id, MessageRole.ASSISTANT).text(text).toolCalls(toolCalls).build();
    }

    /**
     * Creates an assistant message with ordered content.
     *
     * @param id message identity
     * @param content ordered Provider content
     * @param toolCalls proposed calls
     * @return assistant message
     */
    public static AgentMessage assistant(MessageId id, List<MessageContent> content, List<ToolCall> toolCalls) {
        return builder(id, MessageRole.ASSISTANT).content(content).toolCalls(toolCalls).build();
    }

    /**
     * Creates an assistant message with opaque Provider continuation.
     *
     * @param id message identity
     * @param text visible assistant text
     * @param toolCalls proposed calls
     * @param continuation private Provider replay state
     * @return assistant message
     */
    public static AgentMessage assistantWithContinuation(MessageId id, String text, List<ToolCall> toolCalls,
            ProviderContinuation continuation) {
        return builder(id, MessageRole.ASSISTANT)
            .text(text)
            .toolCalls(toolCalls)
            .providerContinuation(continuation)
            .build();
    }

    /**
     * Creates a text Tool-result message with exact causal facts.
     *
     * @param id message identity
     * @param callId correlated Tool call
     * @param text exact Tool-owned text
     * @param toolResult runtime-owned causal facts
     * @param metadata non-causal provenance
     * @return Tool-result message
     */
    public static AgentMessage tool(MessageId id, ToolCallId callId, String text, ToolResultFact toolResult,
            Map<String, String> metadata) {
        return tool(id, callId, ToolResultPayload.text(text), toolResult, metadata);
    }

    /**
     * Creates a Tool-result message with an exact narrow payload.
     *
     * @param id message identity
     * @param callId correlated Tool call
     * @param payload Tool-owned payload
     * @param toolResult runtime-owned causal facts
     * @param metadata non-causal provenance
     * @return Tool-result message
     */
    public static AgentMessage tool(MessageId id, ToolCallId callId, ToolResultPayload payload,
            ToolResultFact toolResult, Map<String, String> metadata) {
        return builder(id, MessageRole.TOOL)
            .inResponseTo(callId)
            .toolResultPayload(payload)
            .toolResult(toolResult)
            .metadata(metadata)
            .build();
    }

    /**
     * Creates a text plus structured Tool-result message.
     *
     * @param id message identity
     * @param callId correlated Tool call
     * @param text exact Tool-owned text
     * @param structuredJson exact structured JSON
     * @param toolResult runtime-owned causal facts
     * @param metadata non-causal provenance
     * @return Tool-result message
     */
    public static AgentMessage toolStructured(MessageId id, ToolCallId callId, String text, String structuredJson,
            ToolResultFact toolResult, Map<String, String> metadata) {
        return tool(id, callId, ToolResultPayload.structured(text, structuredJson), toolResult, metadata);
    }

    private void validateShape() {
        if (!toolCalls.isEmpty() && role != MessageRole.ASSISTANT) {
            throw new IllegalArgumentException("Only ASSISTANT messages may contain Tool calls");
        }
        boolean toolMessage = role == MessageRole.TOOL;
        if (inResponseTo.isPresent() != toolMessage || toolResultPayload.isPresent() != toolMessage
                || toolResult.isPresent() != toolMessage) {
            throw new IllegalArgumentException(
                    "Exactly TOOL messages require correlation, payload and runtime Tool-result facts");
        }
        if (toolMessage && !content.isEmpty()) {
            throw new IllegalArgumentException("Tool-result payload must not be stored as ordinary message content");
        }
        if (providerContinuation.isPresent() && role != MessageRole.ASSISTANT) {
            throw new IllegalArgumentException("Provider continuation requires an ASSISTANT message");
        }
        if (role == MessageRole.SYSTEM && content.stream().anyMatch(part -> !(part instanceof MessageContent.Text))) {
            throw new IllegalArgumentException("SYSTEM messages support text content only");
        }
        if (!toolMessage && content.isEmpty() && toolCalls.isEmpty()) {
            throw new IllegalArgumentException("A message must contain content or Tool calls");
        }
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof AgentMessage that && id.equals(that.id) && role == that.role
                && content.equals(that.content) && toolCalls.equals(that.toolCalls)
                && inResponseTo.equals(that.inResponseTo) && providerContinuation.equals(that.providerContinuation)
                && toolResultPayload.equals(that.toolResultPayload) && toolResult.equals(that.toolResult)
                && metadata.equals(that.metadata);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, role, content, toolCalls, inResponseTo, providerContinuation, toolResultPayload,
                toolResult, metadata);
    }

    @Override
    public String toString() {
        return "AgentMessage[id=" + id + ", role=" + role + ", contentParts=" + content.size() + ", toolCalls="
                + toolCalls.size() + ", correlated=" + inResponseTo.isPresent() + ", continuation="
                + providerContinuation.isPresent() + ", toolPayload=" + toolResultPayload.isPresent()
                + ", metadataEntries=" + metadata.size() + ']';
    }

    /**
     * Mutable assembly surface for one immutable message.
     */
    public static final class Builder {
        private final MessageId id;
        private final MessageRole role;
        private final List<MessageContent> content = new ArrayList<>();
        private final List<ToolCall> toolCalls = new ArrayList<>();
        private ToolCallId inResponseTo;
        private ProviderContinuation providerContinuation;
        private ToolResultPayload toolResultPayload;
        private ToolResultFact toolResult;
        private Map<String, String> metadata = Map.of();

        private Builder(MessageId id, MessageRole role) {
            this.id = Objects.requireNonNull(id, "id");
            this.role = Objects.requireNonNull(role, "role");
        }

        /**
         * Appends one text part to the ordered message content.
         *
         * @param value text part to append
         * @return this builder
         */
        public Builder text(String value) {
            content.add(MessageContent.text(value));
            return this;
        }

        /**
         * Replaces the complete ordered content with a snapshot of the supplied list.
         *
         * @param values complete ordered content
         * @return this builder
         */
        public Builder content(List<MessageContent> values) {
            Objects.requireNonNull(values, "values");
            if (values.size() > MAX_CONTENT_PARTS) {
                throw new IllegalArgumentException("content must contain at most 256 parts");
            }
            content.clear();
            content.addAll(List.copyOf(values));
            return this;
        }

        /**
         * Replaces the assistant-proposed Tool calls with a snapshot of the supplied list.
         *
         * @param values assistant-proposed Tool calls
         * @return this builder
         */
        public Builder toolCalls(List<ToolCall> values) {
            Objects.requireNonNull(values, "values");
            if (values.size() > MAX_TOOL_CALLS) {
                throw new IllegalArgumentException("toolCalls must contain at most 4096 calls");
            }
            toolCalls.clear();
            toolCalls.addAll(List.copyOf(values));
            return this;
        }

        /**
         * Sets the correlated Tool call.
         *
         * @param value correlated Tool call
         * @return this builder
         */
        public Builder inResponseTo(ToolCallId value) {
            inResponseTo = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Sets the opaque Provider continuation.
         *
         * @param value opaque Provider continuation
         * @return this builder
         */
        public Builder providerContinuation(ProviderContinuation value) {
            providerContinuation = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Sets the narrow Tool-owned payload.
         *
         * @param value narrow Tool-owned payload
         * @return this builder
         */
        public Builder toolResultPayload(ToolResultPayload value) {
            toolResultPayload = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Sets the runtime-owned Tool-result facts.
         *
         * @param value runtime-owned Tool-result facts
         * @return this builder
         */
        public Builder toolResult(ToolResultFact value) {
            toolResult = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Sets the bounded message metadata.
         *
         * @param value bounded message metadata
         * @return this builder
         */
        public Builder metadata(Map<String, String> value) {
            metadata = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * {@return immutable validated message}
         */
        public AgentMessage build() {
            return new AgentMessage(this);
        }
    }
}
