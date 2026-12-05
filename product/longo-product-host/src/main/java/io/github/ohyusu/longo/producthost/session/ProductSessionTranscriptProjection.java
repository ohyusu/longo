package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptItem;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPromptAttachment;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPromptReference;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptToolCall;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.producthost.context.ProductPromptDisplayProjection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Product display projection; canonical Session entries and attachment authorization are never changed here.
 */
final class ProductSessionTranscriptProjection {

    private ProductSessionTranscriptProjection() {
    }

    static Optional<CodeSessionTranscriptItem> item(SessionEntry entry) {
        MessageRole role = entry.message().role();
        if (role != MessageRole.USER && role != MessageRole.ASSISTANT && role != MessageRole.TOOL) {
            return Optional.empty();
        }
        if (role == MessageRole.ASSISTANT && "finalization-continuation".equals(entry.metadata().get("causalBoundary"))) {
            return Optional.empty();
        }
        if (role == MessageRole.USER && automaticRecoveryControl(entry.message())) {
            return Optional.empty();
        }
        boolean toolIntent = role == MessageRole.ASSISTANT && !entry.message().toolCalls().isEmpty();
        List<CodeSessionTranscriptToolCall> calls = toolIntent
                ? entry
            .message()
            .toolCalls()
            .stream()
            .limit(AppProtocolLimits.MAX_SESSION_TRANSCRIPT_TOOL_CALLS_PER_ITEM)
            .map(call -> transcriptToolCall(call.id(), call.toolName(), call.input().raw()))
            .toList()
                : List.of();
        ProductPromptDisplayProjection.Display structured = role == MessageRole.USER
                ? ProductPromptDisplayProjection.decode(entry.message().metadata()).orElse(null)
                : null;
        DisplayText display = role == MessageRole.TOOL
                ? new DisplayText("", false, false)
                : displayText(
                        role == MessageRole.USER ? userVisibleText(entry.message(), structured) : entry
                            .message()
                            .requireTextOnly());
        if (display.content().isEmpty()
                && (role == MessageRole.USER || role == MessageRole.ASSISTANT && calls.isEmpty())) {
            display = new DisplayText("[No visible text]", display.truncated(), display.unsafeCharactersReplaced());
        }
        int argumentBudget =
                AppProtocolLimits.MAX_SESSION_TRANSCRIPT_ITEM_BYTES - display.content().getBytes(StandardCharsets.UTF_8).length;
        List<CodeSessionTranscriptToolCall> boundedCalls = new ArrayList<>(calls.size());
        for (CodeSessionTranscriptToolCall call : calls) {
            int bytes = call.argumentsJson().getBytes(StandardCharsets.UTF_8).length;
            boolean truncated = call.argumentsTruncated() || bytes > argumentBudget;
            boundedCalls.add(
                    new CodeSessionTranscriptToolCall(call.toolCallId(), call.toolName(),
                            truncated ? "" : call.argumentsJson(), truncated));
            if (!truncated) {
                argumentBudget -= bytes;
            }
        }
        calls = List.copyOf(boundedCalls);
        List<CodeSessionTranscriptPromptReference> promptReferences = structured == null
                ? List.of()
                : structured
            .references()
            .stream()
            .map(value -> new CodeSessionTranscriptPromptReference(value.type(), value.label()))
            .toList();
        List<CodeSessionTranscriptPromptAttachment> promptAttachments = structured == null
                ? List.of()
                : structured
            .attachments()
            .stream()
            .map(value -> new CodeSessionTranscriptPromptAttachment(value.kind(), value.label(), value.mediaType(),
                    value.bytes()))
            .toList();
        var toolResult = entry.message().toolResult();
        String toolName = role == MessageRole.TOOL ? safeToolFact(toolResult.orElseThrow().toolName(), "tool", 128) : "";
        String toolOutcome =
                role == MessageRole.TOOL ? safeToolFact(toolResult.orElseThrow().outcome().name(), "UNKNOWN", 64) : "";
        String toolErrorCode =
                role == MessageRole.TOOL ? safeToolFact(toolResult.orElseThrow().errorCode(), "", 128) : "";
        return Optional.of(
                new CodeSessionTranscriptItem(entry.sequence(), entry.runId(), entry.message().id(), role,
                        display.content(), display.truncated(), display.unsafeCharactersReplaced(), promptReferences,
                        promptAttachments, structured != null && structured.truncated(), calls,
                        toolIntent && entry.message().toolCalls().size() > calls.size(),
                        role == MessageRole.TOOL ? entry.message().inResponseTo().orElseThrow().value() : "", toolName,
                        toolOutcome, toolErrorCode, entry.createdAt()));
    }

    static boolean automaticRecoveryControl(AgentMessage message) {
        return "true".equals(message.metadata().get(AppProtocol.AUTOMATIC_RECOVERY_CONTROL_METADATA));
    }

    static String userVisibleText(AgentMessage message, ProductPromptDisplayProjection.Display structured) {
        return structured != null ? structured.text() : ProductPromptDisplayProjection.textWithoutTaskBrief(message);
    }

    private static String safeToolFact(String value, String fallback, int maximum) {
        String source = value == null || value.isBlank() ? fallback : value;
        StringBuilder safe = new StringBuilder(Math.min(source.length(), maximum));
        for (int offset = 0; offset < source.length() && safe.length() < maximum; ) {
            int codePoint = source.codePointAt(offset);
            offset += Character.charCount(codePoint);
            int encodedCharacters = Character.charCount(codePoint);
            if (safe.length() + encodedCharacters > maximum) {
                break;
            }
            if ((codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                    || Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT) {
                safe.append('\uFFFD');
            } else {
                safe.appendCodePoint(codePoint);
            }
        }
        return safe.toString();
    }

    private static CodeSessionTranscriptToolCall transcriptToolCall(
            ToolCallId callId, String toolName, String argumentsJson) {
        int bytes = argumentsJson.getBytes(StandardCharsets.UTF_8).length;
        boolean truncated = bytes > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_TOOL_ARGUMENT_BYTES;
        return new CodeSessionTranscriptToolCall(callId, toolName, truncated ? "" : argumentsJson, truncated);
    }

    private static DisplayText displayText(String source) {
        String normalized = source.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder safe = new StringBuilder(normalized.length());
        boolean replaced = false;
        for (int offset = 0; offset < normalized.length(); ) {
            int codePoint = normalized.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if ((codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                    || (codePoint != '\n' && codePoint != '\t'
                    && (Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT
                    || Character.getType(codePoint) == Character.LINE_SEPARATOR
                    || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR))) {
                safe.append('\uFFFD');
                replaced = true;
            } else {
                safe.appendCodePoint(codePoint);
            }
        }
        StringBuilder bounded = new StringBuilder(safe.length());
        int bytes = 0;
        boolean truncated = false;
        for (int offset = 0; offset < safe.length(); ) {
            int codePoint = safe.codePointAt(offset);
            int encoded = utf8Bytes(codePoint);
            if (bytes + encoded > AppProtocolLimits.MAX_SESSION_TRANSCRIPT_ITEM_BYTES) {
                truncated = true;
                break;
            }
            bounded.appendCodePoint(codePoint);
            bytes += encoded;
            offset += Character.charCount(codePoint);
        }
        return new DisplayText(bounded.toString(), truncated, replaced);
    }

    private static int utf8Bytes(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        return codePoint <= 0xFFFF ? 3 : 4;
    }

    private record DisplayText(String content, boolean truncated, boolean unsafeCharactersReplaced) {}
}
