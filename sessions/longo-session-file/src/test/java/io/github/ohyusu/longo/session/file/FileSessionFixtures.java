package io.github.ohyusu.longo.session.file;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CompletionException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Independent, contract-authored input construction; never invokes a production writer.
 */
final class FileSessionFixtures {
    static final SessionId SESSION_ID = SessionId.of("s");
    static final long MAX_SESSION_BYTES = 64L * 1024 * 1024;

    private FileSessionFixtures() {
    }

    static SessionEntry entry(long sequence, String messageId, String text) {
        return new SessionEntry(sequence, RunId.of("r"), AgentMessage.user(MessageId.of(messageId), text), Instant.EPOCH,
                Map.of());
    }

    static String version5Record(SessionId session, long sequence, String messageId, String text) {
        return "{\"schema\":\"compileflow-agent-session-entry/5\",\"sessionId\":" + exact(session.value())
                + ",\"sequence\":" + sequence + ",\"runId\":\"r\",\"createdAt\":{\"epochSecond\":0,\"nano\":0},"
                + "\"metadata\":[],\"message\":{\"id\":" + exact(messageId)
                + ",\"role\":\"USER\",\"content\":[{\"kind\":\"TEXT\",\"text\":" + exact(text)
                + "}],\"toolCalls\":[],\"inResponseTo\":null,\"toolResultPayload\":null,"
                + "\"providerContinuation\":null,\"toolResult\":null,\"metadata\":[]}}";
    }

    static String exact(String value) {
        boolean malformed = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                    i++;
                } else {
                    malformed = true;
                }
            } else if (Character.isLowSurrogate(c)) {
                malformed = true;
            }
        }
        if (malformed) {
            byte[] raw = new byte[value.length() * 2];
            for (int i = 0; i < value.length(); i++) {
                raw[2 * i] = (byte) (value.charAt(i) >>> 8);
                raw[2 * i + 1] = (byte) value.charAt(i);
            }
            return "{\"encoding\":\"utf16be\",\"data\":\"" + Base64.getEncoder().encodeToString(raw) + "\"}";
        }
        StringBuilder result = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\b' -> result.append("\\b");
                case '\f' -> result.append("\\f");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (c < 32) {
                        result.append(String.format("\\u%04X", (int) c));
                    } else {
                        result.append(c);
                    }
                }
            }
        }
        return result.append('"').toString();
    }

    static Path data(Path directory, SessionId session) {
        return directory.resolve(independentKey(session.value()) + ".jsonl");
    }

    static String independentKey(String value) {
        boolean capsule = exact(value).startsWith("{");
        byte[] bytes;
        if (capsule) {
            bytes = new byte[2 * value.length()];
            for (int i = 0; i < value.length(); i++) {
                bytes[2 * i] = (byte) (value.charAt(i) >>> 8);
                bytes[2 * i + 1] = (byte) value.charAt(i);
            }
        } else {
            bytes = value.getBytes(StandardCharsets.UTF_8);
        }
        return (capsule ? "u16-" : "") + digest(bytes);
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static void write(Path directory, SessionId session, String bytes) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(data(directory, session), bytes, StandardCharsets.UTF_8);
    }

    static Throwable failure(Runnable operation) {
        Throwable failure = catchThrowable(operation::run);
        assertThat(failure).as("operation must fail").isNotNull();
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    static void fileFailure(Runnable operation) {
        assertThat(failure(operation)).isInstanceOf(FileSessionStoreException.class);
    }

    static void fileCode(String code, Runnable operation) {
        Throwable failure = failure(operation);
        assertThat(failure).isInstanceOf(FileSessionStoreException.class);
        assertThat(((FileSessionStoreException) failure).code()).isEqualTo(code);
    }
}
