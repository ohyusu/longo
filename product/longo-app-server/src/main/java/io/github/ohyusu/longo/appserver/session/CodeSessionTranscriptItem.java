package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.MessageRole;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One display-safe committed conversation item derived from a Session.
 */
public record CodeSessionTranscriptItem(long sequence, RunId runId, MessageId messageId, MessageRole role,
        String content, boolean contentTruncated, boolean unsafeCharactersReplaced,
        List<CodeSessionTranscriptPromptReference> promptReferences,
        List<CodeSessionTranscriptPromptAttachment> promptAttachments, boolean structuredInputTruncated,
        List<CodeSessionTranscriptToolCall> toolCalls, boolean toolCallsTruncated, String inResponseTo, String toolName,
        String toolOutcome, String toolErrorCode, Instant createdAt) {
    /**
     * Validates the narrow user-visible transcript projection.
     */
    public CodeSessionTranscriptItem {
        if (sequence < 1) {
            throw new IllegalArgumentException("sequence must be positive");
        }
        runId = Objects.requireNonNull(runId, "runId");
        messageId = Objects.requireNonNull(messageId, "messageId");
        role = Objects.requireNonNull(role, "role");
        if (role != MessageRole.USER && role != MessageRole.ASSISTANT && role != MessageRole.TOOL) {
            throw new IllegalArgumentException("transcript role must be USER, ASSISTANT, or TOOL");
        }
        content = Objects.requireNonNull(content, "content");
        if (content.getBytes(StandardCharsets.UTF_8).length > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_ITEM_BYTES) {
            throw new IllegalArgumentException("transcript content exceeds its UTF-8 byte bound");
        }
        for (int offset = 0; offset < content.length(); ) {
            int codePoint = content.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if ((codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                    || (codePoint != '\n' && codePoint != '\t'
                    && (Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT
                    || Character.getType(codePoint) == Character.LINE_SEPARATOR
                    || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR))) {
                throw new IllegalArgumentException("transcript content contains an unsafe display character");
            }
        }
        promptReferences = List.copyOf(Objects.requireNonNull(promptReferences, "promptReferences"));
        promptAttachments = List.copyOf(Objects.requireNonNull(promptAttachments, "promptAttachments"));
        if (promptReferences.size() > 256 || promptAttachments.size() > 32
                || promptReferences.stream().anyMatch(Objects::isNull)
                || promptAttachments.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("structured USER display exceeds its item bound");
        }
        toolCalls = List.copyOf(Objects.requireNonNull(toolCalls, "toolCalls"));
        if (toolCalls.size() > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_TOOL_CALLS_PER_ITEM
                || toolCalls.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("toolCalls exceeds its bounded item count");
        }
        inResponseTo = Objects.requireNonNull(inResponseTo, "inResponseTo");
        if (!inResponseTo.isEmpty() && !ToolCallId.of(inResponseTo).value().equals(inResponseTo)) {
            throw new IllegalArgumentException("inResponseTo must preserve the exact canonical Tool identity");
        }
        toolName = optionalText(toolName, "toolName", 128);
        toolOutcome = optionalText(toolOutcome, "toolOutcome", 64);
        toolErrorCode = optionalText(toolErrorCode, "toolErrorCode", 128);
        if (role == MessageRole.USER
                && (content.isEmpty() || !toolCalls.isEmpty() || toolCallsTruncated || !inResponseTo.isEmpty()
                || !toolName.isEmpty() || !toolOutcome.isEmpty() || !toolErrorCode.isEmpty())
                || role == MessageRole.ASSISTANT
                && (!promptReferences.isEmpty() || !promptAttachments.isEmpty() || structuredInputTruncated
                || inResponseTo.length() > 0 || !toolName.isEmpty() || !toolOutcome.isEmpty()
                || !toolErrorCode.isEmpty() || toolCalls.isEmpty() && content.isEmpty())
                || role == MessageRole.TOOL
                && (!promptReferences.isEmpty() || !promptAttachments.isEmpty() || structuredInputTruncated
                || !content.isEmpty() || !toolCalls.isEmpty() || toolCallsTruncated || inResponseTo.isEmpty()
                || toolName.isEmpty() || toolOutcome.isEmpty())) {
            throw new IllegalArgumentException("transcript item has an invalid role-dependent shape");
        }
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
    }

    @Override
    public String toString() {
        return "CodeSessionTranscriptItem[sequence=" + sequence + ", runId=" + runId + ", messageId=" + messageId
                + ", role=" + role + ", contentBytes=" + content.getBytes(StandardCharsets.UTF_8).length
                + ", contentTruncated=" + contentTruncated + ", toolCalls=" + toolCalls.size() + ", toolCallsTruncated="
                + toolCallsTruncated + ", toolResult=" + !inResponseTo.isEmpty() + ']';
    }

    private static String optionalText(String value, String name, int maximum) {
        String text = Objects.requireNonNull(value, name);
        if (text.length() > maximum) {
            throw new IllegalArgumentException(name + " exceeds its character bound");
        }
        for (int offset = 0; offset < text.length(); ) {
            int codePoint = text.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if ((codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                    || Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT) {
                throw new IllegalArgumentException(name + " contains an unsafe character");
            }
        }
        return text;
    }
}
