package com.alibaba.compileflow.agent.api.message;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.tool.ToolCall;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Provider-neutral message. Tool arguments and structured tool results remain
 * lossless JSON strings so the kernel never silently changes provider or tool
 * output.
 */
public record AgentMessage(
        MessageId id,
        MessageRole role,
        String text,
        List<ToolCall> toolCalls,
        Optional<ToolCallId> inResponseTo,
        Optional<String> structuredJson,
        Map<String, String> metadata) {

    private static final int MAX_TOOL_CALLS_PER_MESSAGE = 4_096;

    /**
     * Validates the role-dependent message shape and freezes collections.
     *
     * @param id message identity
     * @param role semantic role
     * @param text lossless text content
     * @param toolCalls tool calls proposed by an assistant
     * @param inResponseTo call correlated by a tool result
     * @param structuredJson optional canonical JSON for a tool result
     * @param metadata bounded message metadata
     */
    public AgentMessage {
        id = Objects.requireNonNull(id, "id");
        role = Objects.requireNonNull(role, "role");
        text = AgentApiValues.requireContent(text, "text", 4_194_304);
        toolCalls = AgentApiValues.immutableList(toolCalls, "toolCalls");
        if (toolCalls.size() > MAX_TOOL_CALLS_PER_MESSAGE) {
            throw new IllegalArgumentException(
                    "toolCalls must contain at most 4096 calls");
        }
        inResponseTo = Objects.requireNonNull(inResponseTo, "inResponseTo");
        structuredJson = Objects.requireNonNull(
                structuredJson, "structuredJson")
                .map(value -> AgentApiValues.requireText(
                        value, "structuredJson", 4_194_304));
        metadata = AgentApiValues.immutableStringMap(metadata, "metadata");
        validateShape(role, text, toolCalls, inResponseTo, structuredJson);
    }

    /** Creates a message without structured tool-result content. */
    public AgentMessage(
            MessageId id,
            MessageRole role,
            String text,
            List<ToolCall> toolCalls,
            Optional<ToolCallId> inResponseTo,
            Map<String, String> metadata) {
        this(
                id, role, text, toolCalls, inResponseTo,
                Optional.empty(), metadata);
    }

    private static void validateShape(
            MessageRole role,
            String text,
            List<ToolCall> toolCalls,
            Optional<ToolCallId> inResponseTo,
            Optional<String> structuredJson) {
        if (!toolCalls.isEmpty() && role != MessageRole.ASSISTANT) {
            throw new IllegalArgumentException(
                    "Only ASSISTANT messages may contain tool calls");
        }
        if (inResponseTo.isPresent() != (role == MessageRole.TOOL)) {
            throw new IllegalArgumentException(
                    "Exactly TOOL messages must reference a tool call");
        }
        if (structuredJson.isPresent() && role != MessageRole.TOOL) {
            throw new IllegalArgumentException(
                    "Only TOOL messages may contain structured JSON");
        }
        if (text.isEmpty() && toolCalls.isEmpty()
                && role != MessageRole.TOOL) {
            throw new IllegalArgumentException(
                    "A message must contain text or tool calls");
        }
    }

    /**
     * Creates a system instruction message.
     *
     * @param id message identity
     * @param text instruction content
     * @return system message
     */
    public static AgentMessage system(MessageId id, String text) {
        return new AgentMessage(
                id, MessageRole.SYSTEM, text, List.of(),
                Optional.empty(), Optional.empty(), Map.of());
    }

    /**
     * Creates a user input message.
     *
     * @param id message identity
     * @param text user content
     * @return user message
     */
    public static AgentMessage user(MessageId id, String text) {
        return new AgentMessage(
                id, MessageRole.USER, text, List.of(),
                Optional.empty(), Optional.empty(), Map.of());
    }

    /**
     * Creates ephemeral provider-visible context.
     *
     * @param id message identity
     * @param text context content
     * @param metadata context provenance
     * @return context message
     */
    public static AgentMessage context(
            MessageId id, String text, Map<String, String> metadata) {
        return new AgentMessage(
                id, MessageRole.CONTEXT, text, List.of(),
                Optional.empty(), Optional.empty(), metadata);
    }

    /**
     * Creates an assistant message, optionally proposing tools.
     *
     * @param id message identity
     * @param text assistant text
     * @param toolCalls proposed tool calls
     * @return assistant message
     */
    public static AgentMessage assistant(
            MessageId id, String text, List<ToolCall> toolCalls) {
        return new AgentMessage(
                id, MessageRole.ASSISTANT, text, toolCalls,
                Optional.empty(), Optional.empty(), Map.of());
    }

    /**
     * Creates a tool result message without metadata.
     *
     * @param id message identity
     * @param callId correlated tool call
     * @param text result content
     * @return tool result message
     */
    public static AgentMessage tool(
            MessageId id, ToolCallId callId, String text) {
        return tool(id, callId, text, Map.of());
    }

    /**
     * Creates a tool result message.
     *
     * @param id message identity
     * @param callId correlated tool call
     * @param text result content
     * @param metadata result status and provenance
     * @return tool result message
     */
    public static AgentMessage tool(
            MessageId id,
            ToolCallId callId,
            String text,
            Map<String, String> metadata) {
        return new AgentMessage(
                id, MessageRole.TOOL, text, List.of(),
                Optional.of(callId), Optional.empty(), metadata);
    }

    /** Creates a tool result retaining canonical structured JSON losslessly. */
    public static AgentMessage toolStructured(
            MessageId id,
            ToolCallId callId,
            String text,
            String structuredJson,
            Map<String, String> metadata) {
        return new AgentMessage(
                id, MessageRole.TOOL, text, List.of(),
                Optional.of(callId), Optional.of(structuredJson), metadata);
    }
}
