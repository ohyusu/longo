package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * One bounded Tool identity and canonical input retained for safe Session timeline recovery.
 */
public record CodeSessionTranscriptToolCall(ToolCallId toolCallId, String toolName, String argumentsJson,
        boolean argumentsTruncated) {
    /**
     * Validates one provider-neutral Tool identity with bounded canonical arguments.
     */
    public CodeSessionTranscriptToolCall {
        toolCallId = Objects.requireNonNull(toolCallId, "toolCallId");
        toolName = Objects.requireNonNull(toolName, "toolName");
        if (toolName.isBlank() || toolName.length() > 128) {
            throw new IllegalArgumentException("toolName must contain at most 128 characters");
        }
        argumentsJson = Objects.requireNonNull(argumentsJson, "argumentsJson");
        if (argumentsJson.getBytes(StandardCharsets.UTF_8).length > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_TOOL_ARGUMENT_BYTES
                || argumentsTruncated && !argumentsJson.isEmpty()) {
            throw new IllegalArgumentException("Tool arguments exceed their bound or have an invalid truncation shape");
        }
    }
}
