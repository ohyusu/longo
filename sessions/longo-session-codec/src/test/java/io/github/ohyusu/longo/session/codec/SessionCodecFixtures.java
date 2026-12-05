package io.github.ohyusu.longo.session.codec;

import java.util.Locale;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;

final class SessionCodecFixtures {
    static final int CAP = 67_108_863;
    static final SessionId SESSION = SessionId.of("s");

    private SessionCodecFixtures() {
    }

    record Fixture(SessionId session, SessionEntry entry) {}

    static byte[] resource(String name) {
        try (var input = SessionCodecFixtures.class.getResourceAsStream("/session-codec/" + name)) {
            if (input == null) {
                throw new AssertionError("Missing independent fixture " + name);
            }
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    static String raw(String id) {
        return new String(resource(id + ".json"), StandardCharsets.UTF_8);
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String lone(int offset) {
        return String.valueOf((char) (0xD800 + offset));
    }

    static String units(int... values) {
        char[] chars = new char[values.length];
        for (int i = 0; i < values.length; i++) {
            chars[i] = (char) values[i];
        }
        return new String(chars);
    }

    static String quote(String value) {
        StringBuilder out = new StringBuilder().append((char) 34);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == 34 || c == 92) {
                out.append((char) 92).append(c);
            } else if (c < 32 || Character.isSurrogate(c)) {
                out.append((char) 92).append('u');
                String hex = Integer.toHexString(c).toUpperCase(Locale.ROOT);
                out.append("0".repeat(4 - hex.length())).append(hex);
            } else {
                out.append(c);
            }
        }
        return out.append((char) 34).toString();
    }

    static String field(String name, String token) {
        return quote(name) + ":" + token;
    }

    static String object(String... fields) {
        return "{" + String.join(",", fields) + "}";
    }

    static String array(String... values) {
        return "[" + String.join(",", values) + "]";
    }

    static String replace(String source, String before, String after) {
        int at = source.indexOf(before);
        if (at < 0) {
            throw new AssertionError("Fixture marker missing");
        }
        return source.substring(0, at) + after + source.substring(at + before.length());
    }

    static String textEntry(String token) {
        return replace(raw("user-minimal"), field("text", quote("hello")), field("text", token));
    }

    static String capsule(String data) {
        return object(field("encoding", quote("utf16be")), field("data", quote(data)));
    }

    static String metadata(String key, String value) {
        return object(field("key", key), field("value", value));
    }

    static SessionEntry entry(AgentMessage message) {
        return new SessionEntry(1, RunId.of("r"), message, Instant.EPOCH, Map.of());
    }

    static AgentMessage message(MessageRole role, List<MessageContent> content) {
        return AgentMessage.builder(MessageId.of("m"), role).content(content).build();
    }

    static SessionEntry textEntryValue(String value) {
        return entry(message(MessageRole.USER, List.of(MessageContent.text(value))));
    }

    static ResourceDescriptor.Embedded binary(byte[] bytes, String name) {
        return ResourceDescriptor.embedded("application/octet-stream", bytes, Optional.ofNullable(name));
    }

    static ResourceDescriptor.Reference reference(String uri, Instant expiry, String name) {
        return new ResourceDescriptor.Reference(URI.create(uri), "text/plain", Optional.ofNullable(expiry),
                Optional.ofNullable(name));
    }

    static ToolResultFact fact(String outcome, String admission, String disposition) {
        return new ToolResultFact("tool", ToolResult.Outcome.valueOf(outcome),
                ToolResult.ResultAdmission.valueOf(admission), ToolResult.Disposition.valueOf(disposition),
                outcome.equals("SUCCEEDED") ? "" : "failure", admission.equals("REJECTED") ? "rejected" : "");
    }

    static ToolResultFact success() {
        return fact("SUCCEEDED", "NOT_APPLICABLE", "CONTINUE");
    }

    static AgentMessage tool(ToolResultPayload payload, ToolResultFact fact) {
        return AgentMessage.tool(MessageId.of("m"), ToolCallId.of("c"), payload, fact, Map.of());
    }

    static Fixture fixture(String id) {
        if (id.startsWith("fact-")) {
            String[] fields = id.substring(5).split("-");
            return new Fixture(SESSION, entry(tool(ToolResultPayload.text(""), fact(fields[0], fields[1], fields[2]))));
        }
        SessionEntry value;
        switch (id) {
            case "user-minimal" -> value = textEntryValue("hello");
            case "system-empty" -> value = entry(message(MessageRole.SYSTEM, List.of(MessageContent.text(""))));
            case "context-reference" -> value = entry(
                    message(MessageRole.CONTEXT,
                            List.of(MessageContent.resource(
                                    reference("https://example.test/路径?a=%2f", Instant.ofEpochSecond(-1, 123456789),
                                            "file")))));
            case "user-embedded" -> value = entry(
                    message(MessageRole.USER,
                            List.of(MessageContent.resource(binary(new byte[0], null)),
                                    MessageContent.resource(binary(new byte[] {0}, "one")),
                                    MessageContent.resource(binary(new byte[] {0, (byte) 255}, "two")),
                                    MessageContent.resource(binary(new byte[] {0, 1, (byte) 255}, "three")))));
            case "user-provider" -> value = entry(
                    message(MessageRole.USER,
                            List.of(MessageContent.resource(
                                    new ResourceDescriptor.ProviderOwned(" ", "  ", "image/png", Optional.of(" n "))))));
            case "assistant-calls" -> value = entry(AgentMessage
                .builder(MessageId.of("m"), MessageRole.ASSISTANT)
                .toolCalls(List.of(ToolCall.json(ToolCallId.of("c1"), "json", " {\"n\":1e400} ",
                                Map.of("z", "last", "a", "first")),
                        ToolCall.freeForm(ToolCallId.of("c2"), "free", "", Map.of())))
                .providerContinuation(new ProviderContinuation("provider", Optional.of("model"), "protocol", "opaque"))
                .build());
            case "assistant-continuation" -> value = entry(AgentMessage
                .builder(MessageId.of("m"), MessageRole.ASSISTANT)
                .text("a")
                .providerContinuation(new ProviderContinuation("p", Optional.empty(), "q", ""))
                .build());
            case "tool-resources" -> value = entry(
                    tool(ToolResultPayload.of(List.of(new ToolResultPayload.Resource(
                                                    binary(new byte[] {0, (byte) 255}, "bin")),
                                            new ToolResultPayload.Resource(reference("urn:example:a%2f", null, null))),
                                    Optional.empty()), success()));
            case "tool-structured-only" -> value = entry(
                    tool(ToolResultPayload.of(List.of(), Optional.of("  {\"n\":1e400,\"z\":-0}  ")), success()));
            case "escapes" -> value = textEntryValue(
                    units(0, 1, 8, 9, 10, 12, 13, 31, 34, 47, 92, 0x2028, 0x2029, 0xD83D, 0xDE00, 0x4E2D));
            case "metadata-order" -> {
                Map<String, String> metadata = new LinkedHashMap<>();
                metadata.put(units(0xFFFD), "replacement");
                metadata.put(units(0xD83D, 0xDE00), "pair");
                metadata.put(lone(0), "high");
                metadata.put("a", "ascii");
                metadata.put(units(0xDC00), "low");
                AgentMessage msg =
                        AgentMessage
                    .builder(MessageId.of("m"), MessageRole.USER)
                    .text("hello")
                    .metadata(metadata)
                    .build();
                value = new SessionEntry(1, RunId.of("r"), msg, Instant.EPOCH, metadata);
            }
            case "instant-min" -> value = new SessionEntry(Long.MAX_VALUE, RunId.of("r"),
                    textEntryValue("hello").message(), Instant.MIN, Map.of());
            case "instant-max" -> value = new SessionEntry(1, RunId.of("r"), textEntryValue("hello").message(),
                    Instant.MAX, Map.of());
            case "exact-assistant" -> {
                AgentMessage msg = AgentMessage
                    .builder(MessageId.of("m" + lone(1)), MessageRole.ASSISTANT)
                    .text("t" + lone(11))
                    .toolCalls(List.of(ToolCall.json(ToolCallId.of("c" + lone(2)), "tool" + lone(3), "raw" + lone(4),
                            Map.of("k" + lone(5), "v" + lone(6)))))
                    .providerContinuation(
                            new ProviderContinuation("p" + lone(7), Optional.of("x" + lone(8)), "q" + lone(9),
                                    "opaque" + lone(10)))
                    .metadata(Map.of("K" + lone(14), "value" + lone(15)))
                    .build();
                value = new SessionEntry(1, RunId.of("r" + units(0xDC00)), msg, Instant.EPOCH,
                        Map.of("k" + lone(12), "v" + lone(13)));
                return new Fixture(SessionId.of("s" + lone(0)), value);
            }
            case "exact-resource" -> value = entry(
                    message(MessageRole.USER,
                            List.of(MessageContent.resource(
                                    new ResourceDescriptor.ProviderOwned("p" + lone(0), "r" + units(0xDC00), "image/png",
                                            Optional.of("n" + lone(1)))))));
            case "exact-tool-rejected" -> value = entry(
                    tool(ToolResultPayload.text(""),
                            new ToolResultFact("tool", ToolResult.Outcome.SUCCEEDED, ToolResult.ResultAdmission.REJECTED,
                                    ToolResult.Disposition.STOP, "", "a" + lone(0))));
            case "exact-tool-failure" -> {
                ToolResultFact f = new ToolResultFact("tool" + lone(16), ToolResult.Outcome.KNOWN_FAILURE,
                        ToolResult.Disposition.CONTINUE, "e" + lone(17));
                AgentMessage msg = AgentMessage.tool(MessageId.of("m"), ToolCallId.of("c" + lone(18)),
                        ToolResultPayload.of(List.of(new ToolResultPayload.Text(lone(19))),
                                Optional.of("raw" + lone(20))), f, Map.of());
                value = entry(msg);
            }
            default -> throw new AssertionError("Unknown independently authored vector " + id);
        }
        return new Fixture(SESSION, value);
    }

    static SessionEntry decode(String raw) {
        return SessionEntryCodec.decode(SESSION, utf8(raw), CAP);
    }

    static void rejects(String raw, SessionEntryCodecException.Reason reason) {
        rejects(SESSION, utf8(raw), CAP, reason);
    }

    static void rejects(SessionId session, byte[] bytes, int cap, SessionEntryCodecException.Reason reason) {
        SessionEntryCodecException failure =
                assertThrows(SessionEntryCodecException.class, () -> SessionEntryCodec.decode(session, bytes, cap));
        error(failure, reason);
    }

    static void error(SessionEntryCodecException failure, SessionEntryCodecException.Reason reason) {
        assertEquals(reason, failure.reason());
        String message = switch (reason) {
            case INVALID_CONFIGURATION -> "Invalid session codec configuration";
            case ENTRY_TOO_LARGE -> "Session entry exceeds its byte limit";
            case UNSUPPORTED_SCHEMA -> "Unsupported retained session schema";
            case INVALID_RETAINED_ENTRY -> "Invalid retained session entry";
            case SESSION_MISMATCH -> "Retained session identity does not match";
            case CONTENT_REPRESENTATION_UNAVAILABLE -> "Retained content representation is unavailable";
            case ENCODING_FAILURE -> "Session entry encoding failed";
        };
        assertEquals(message, failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }
}
