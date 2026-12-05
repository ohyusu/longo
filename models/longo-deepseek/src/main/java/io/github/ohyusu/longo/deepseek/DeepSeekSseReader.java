package io.github.ohyusu.longo.deepseek;

import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel.InvalidStreamResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * Strict UTF-8 Server-Sent Events reader with aggregate and line bounds.
 */
final class DeepSeekSseReader {
    static final long MAX_STREAM_CHARACTERS = 67_108_864;
    private static final int MAX_SSE_LINE_CHARACTERS = 16_777_216;
    static final int MAX_SSE_EVENT_CHARACTERS = 16_777_216;
    private final InputStreamReader reader;
    private final StringBuilder line = new StringBuilder();
    private final StringBuilder data = new StringBuilder();
    private boolean hasData;
    private long totalCharacters;

    DeepSeekSseReader(InputStream input) {
        reader = new InputStreamReader(input,
                StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT));
    }

    void read(Consumer<String> events) throws IOException {
        char[] buffer = new char[4_096];
        boolean swallowLineFeed = false;
        boolean firstCharacter = true;
        int count;
        while ((count = reader.read(buffer)) >= 0) {
            for (int index = 0; index < count; index++) {
                char character = buffer[index];
                reserveCharacter();
                if (firstCharacter) {
                    firstCharacter = false;
                    if (character == '\uFEFF') {
                        continue;
                    }
                }
                if (swallowLineFeed) {
                    swallowLineFeed = false;
                    if (character == '\n') {
                        continue;
                    }
                }
                if (character == '\r') {
                    finishLine(events);
                    swallowLineFeed = true;
                } else if (character == '\n') {
                    finishLine(events);
                } else {
                    if (line.length() >= MAX_SSE_LINE_CHARACTERS) {
                        throw new InvalidStreamResponse("DeepSeek SSE line exceeds 16 MiB");
                    }
                    line.append(character);
                }
            }
        }
        // EOF does not dispatch an event that lacked its terminating blank line.
    }

    private void reserveCharacter() {
        totalCharacters++;
        if (totalCharacters > MAX_STREAM_CHARACTERS) {
            throw new InvalidStreamResponse("DeepSeek SSE exceeds the 64 MiB aggregate limit");
        }
    }

    private void finishLine(Consumer<String> events) {
        String value = line.toString();
        line.setLength(0);
        processLine(value, events);
    }

    private void processLine(String value, Consumer<String> events) {
        if (value.isEmpty()) {
            dispatch(events);
            return;
        }
        if (value.charAt(0) == ':') {
            return;
        }
        int separator = value.indexOf(':');
        String field = separator < 0 ? value : value.substring(0, separator);
        String fieldValue = separator < 0 ? "" : value.substring(separator + 1);
        if (fieldValue.startsWith(" ")) {
            fieldValue = fieldValue.substring(1);
        }
        if (!"data".equals(field)) {
            return;
        }
        if ((long) data.length() + fieldValue.length() + 1 > MAX_SSE_EVENT_CHARACTERS) {
            throw new InvalidStreamResponse("DeepSeek SSE event exceeds 16 MiB");
        }
        data.append(fieldValue).append('\n');
        hasData = true;
    }

    private void dispatch(Consumer<String> events) {
        if (!hasData) {
            return;
        }
        data.setLength(data.length() - 1);
        String value = data.toString();
        data.setLength(0);
        hasData = false;
        events.accept(value);
    }
}
