package io.github.ohyusu.longo.appserver.task;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Java Product Host resolution of one editor-independent prompt intent.
 */
public record CodePromptResolution(String text, Map<String, String> messageMetadata) {
    private static final String CONTROL_DISPLAY_PREVIEW_METADATA = "compileflow.runtime.control.display-preview";
    // Core publishes 1,024 code points and uses the next one to detect truncation.
    private static final int CONTROL_PREVIEW_LOOKAHEAD = 1_025;

    /**
     * Validates the bounded USER content and provenance projected to Runtime.
     */
    public CodePromptResolution {
        text = Objects.requireNonNull(text, "text");
        if (text.isBlank() || text.length() > 524_288) {
            throw new IllegalArgumentException("Resolved prompt must contain 1-524288 characters");
        }
        Objects.requireNonNull(messageMetadata, "messageMetadata");
        if (messageMetadata.size() > 32) {
            throw new IllegalArgumentException("Resolved prompt metadata contains too many entries");
        }
        Map<String, String> exact = new LinkedHashMap<>();
        int characters = 0;
        for (Map.Entry<String, String> entry : messageMetadata.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), "metadata key");
            String value = Objects.requireNonNull(entry.getValue(), "metadata value");
            if (key.isBlank() || !key.equals(key.trim()) || key.length() > 128 || value.length() > 4_096) {
                throw new IllegalArgumentException("Resolved prompt metadata is outside its bounds");
            }
            characters = Math.addExact(characters, key.length() + value.length());
            if (characters > 32_768 || exact.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("Resolved prompt metadata is ambiguous or too large");
            }
        }
        messageMetadata = Map.copyOf(exact);
    }

    /** Builds the canonical control and keeps its submitted display text separate from resolved context. */
    public AgentMessage controlMessage(MessageId inputId, AppProtocol.ProductPromptSubmission submission) {
        String preview = displayObjective(submission);
        if (preview.codePointCount(0, preview.length()) > CONTROL_PREVIEW_LOOKAHEAD) {
            preview = preview.substring(0, preview.offsetByCodePoints(0, CONTROL_PREVIEW_LOOKAHEAD));
        }
        Map<String, String> metadata = new LinkedHashMap<>(messageMetadata);
        metadata.put(CONTROL_DISPLAY_PREVIEW_METADATA, preview);
        return AgentMessage.builder(inputId, MessageRole.USER).text(text).metadata(metadata).build();
    }

    /** Returns the bounded objective shown to the user for a submitted document. */
    public static String displayObjective(AppProtocol.ProductPromptSubmission prompt) {
        StringBuilder objective = new StringBuilder();
        for (AppProtocol.ProductPromptPart part : prompt.parts()) {
            if (part.kind() == AppProtocol.ProductPromptPartKind.TEXT) {
                objective.append(part.text());
            } else {
                objective.append('[').append(part.referenceLabel()).append(']');
            }
        }
        for (AppProtocol.ProductPromptAttachment attachment : prompt.attachments()) {
            objective.append(" [").append(attachment.label()).append(']');
        }
        String collapsed = objective.toString().replaceAll("\\s+", " ").trim();
        if (collapsed.length() <= 8_192) {
            return collapsed;
        }
        int end = 8_191;
        if (Character.isHighSurrogate(collapsed.charAt(end - 1)) && Character.isLowSurrogate(collapsed.charAt(end))) {
            end--;
        }
        return collapsed.substring(0, end) + "…";
    }

    @Override
    public String toString() {
        return "CodePromptResolution[textChars=" + text.length() + ", metadataEntries=" + messageMetadata.size() + ']';
    }
}
