package io.github.ohyusu.longo.api.tool;

import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable Provider-proposed Tool invocation.
 *
 * <p>The exact input value is retained without parsing or rewriting. Its schema
 * or grammar belongs to the frozen Tool binding, not to this proposal.</p>
 */
public final class ToolCall {
    private final ToolCallId id;
    private final String toolName;
    private final ToolInput input;
    private final Map<String, String> metadata;

    private ToolCall(ToolCallId id, String toolName, ToolInput input, Map<String, String> metadata) {
        this.id = Objects.requireNonNull(id, "id");
        this.toolName = ApiValues.requireText(toolName, "toolName", 128);
        this.input = Objects.requireNonNull(input, "input");
        this.metadata = ApiValues.immutableStringMap(metadata, "metadata");
    }

    /**
     * Creates a JSON function call without Provider metadata.
     *
     * @param id Provider call identity
     * @param toolName exact Tool name
     * @param rawJson exact unparsed JSON input
     */
    public ToolCall(ToolCallId id, String toolName, String rawJson) {
        this(id, toolName, ToolInput.json(rawJson), Map.of());
    }

    /**
     * Creates a JSON function call with bounded Provider metadata.
     *
     * @param id Provider call identity
     * @param toolName exact Tool name
     * @param rawJson exact unparsed JSON input
     * @param metadata bounded Provider evidence
     */
    public ToolCall(ToolCallId id, String toolName, String rawJson, Map<String, String> metadata) {
        this(id, toolName, ToolInput.json(rawJson), metadata);
    }

    /**
     * Creates a JSON function call.
     *
     * @param id Provider call identity
     * @param toolName exact Tool name
     * @param rawJson exact unparsed JSON input
     * @param metadata bounded Provider evidence
     * @return immutable call
     */
    public static ToolCall json(ToolCallId id, String toolName, String rawJson, Map<String, String> metadata) {
        return new ToolCall(id, toolName, ToolInput.json(rawJson), metadata);
    }

    /**
     * Creates a free-form custom Tool call.
     *
     * @param id Provider call identity
     * @param toolName exact Tool name
     * @param rawText exact unparsed text input
     * @param metadata bounded Provider evidence
     * @return immutable call
     */
    public static ToolCall freeForm(ToolCallId id, String toolName, String rawText, Map<String, String> metadata) {
        return new ToolCall(id, toolName, ToolInput.freeForm(rawText), metadata);
    }

    /**
     * Reconstructs a call from a versioned trusted codec.
     *
     * @param id Provider call identity
     * @param toolName exact Tool name
     * @param input exact decoded input value
     * @param metadata bounded Provider evidence
     * @return immutable call
     */
    public static ToolCall of(ToolCallId id, String toolName, ToolInput input, Map<String, String> metadata) {
        return new ToolCall(id, toolName, input, metadata);
    }

    /**
     * {@return stable Provider call identity}
     */
    public ToolCallId id() {
        return id;
    }

    /**
     * {@return exact Tool name to resolve against the frozen binding}
     */
    public String toolName() {
        return toolName;
    }

    /**
     * {@return exact JSON or free-form Provider input}
     */
    public ToolInput input() {
        return input;
    }

    /**
     * {@return immutable bounded Provider evidence}
     */
    public Map<String, String> metadata() {
        return metadata;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof ToolCall that && id.equals(that.id) && toolName.equals(that.toolName)
                && input.equals(that.input) && metadata.equals(that.metadata);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, toolName, input, metadata);
    }

    @Override
    public String toString() {
        return "ToolCall[id=" + id + ", name=" + toolName + ", input=" + input.getClass().getSimpleName()
                + ", inputBytes=" + input.raw().getBytes(StandardCharsets.UTF_8).length + ", metadataEntries="
                + metadata.size() + ']';
    }
}
