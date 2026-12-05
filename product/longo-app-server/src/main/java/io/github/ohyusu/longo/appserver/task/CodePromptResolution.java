package io.github.ohyusu.longo.appserver.task;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Java Product Host resolution of one editor-independent prompt intent.
 */
public record CodePromptResolution(String text, Map<String, String> messageMetadata) {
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

    @Override
    public String toString() {
        return "CodePromptResolution[textChars=" + text.length() + ", metadataEntries=" + messageMetadata.size() + ']';
    }
}
