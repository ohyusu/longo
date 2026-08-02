package com.alibaba.compileflow.agent.api.tool;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Result returned by a tool handler. A successful result may retain separate
 * human-readable content and canonical JSON; the runner validates JSON syntax
 * and any declared Tool output schema before transcript commit.
 */
public record ToolResult(
        Status status,
        String content,
        String errorCode,
        Map<String, String> metadata,
        Optional<String> structuredJson) {

    public ToolResult {
        if (status == null) {
            throw new NullPointerException("status");
        }
        content = AgentApiValues.requireContent(content, "content", 4_194_304);
        errorCode = AgentApiValues.requireContent(errorCode, "errorCode", 128);
        metadata = AgentApiValues.immutableStringMap(metadata, "metadata");
        structuredJson = Objects.requireNonNull(
                structuredJson, "structuredJson")
                .map(value -> AgentApiValues.requireText(
                        value, "structuredJson", 4_194_304));
        if (status == Status.SUCCESS && !errorCode.isEmpty()) {
            throw new IllegalArgumentException(
                    "Successful tool results cannot contain an errorCode");
        }
        if (status != Status.SUCCESS && errorCode.isBlank()) {
            throw new IllegalArgumentException(
                    "Failed tool results require a stable errorCode");
        }
        if (status != Status.SUCCESS && structuredJson.isPresent()) {
            throw new IllegalArgumentException(
                    "Only successful tool results may contain structured JSON");
        }
    }

    /** Creates an unstructured result for source compatibility. */
    public ToolResult(
            Status status,
            String content,
            String errorCode,
            Map<String, String> metadata) {
        this(status, content, errorCode, metadata, Optional.empty());
    }

    public static ToolResult success(String content) {
        return new ToolResult(Status.SUCCESS, content, "", Map.of());
    }

    /** Creates a successful result with human-readable and canonical JSON forms. */
    public static ToolResult successStructured(
            String content, String structuredJson) {
        return new ToolResult(
                Status.SUCCESS,
                content,
                "",
                Map.of(),
                Optional.of(structuredJson));
    }

    /** Creates a successful result whose canonical JSON is also its content. */
    public static ToolResult successJson(String structuredJson) {
        return successStructured(structuredJson, structuredJson);
    }

    public static ToolResult recoverableFailure(
            String code, String content) {
        return new ToolResult(
                Status.RECOVERABLE_FAILURE, content, code, Map.of());
    }

    public static ToolResult terminalFailure(
            String code, String content) {
        return new ToolResult(
                Status.TERMINAL_FAILURE, content, code, Map.of());
    }

    public static ToolResult unknown(String code, String content) {
        return new ToolResult(Status.UNKNOWN, content, code, Map.of());
    }

    public enum Status {
        SUCCESS,
        RECOVERABLE_FAILURE,
        TERMINAL_FAILURE,
        UNKNOWN
    }
}
