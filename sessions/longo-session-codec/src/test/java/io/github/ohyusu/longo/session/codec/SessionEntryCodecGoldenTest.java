package io.github.ohyusu.longo.session.codec;

import java.util.concurrent.Callable;
import static io.github.ohyusu.longo.session.codec.SessionCodecFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class SessionEntryCodecGoldenTest {
    @TestFactory
    Stream<DynamicTest> fixedIndependentGoldenBytesAndTypedValues() {
        String manifest = new String(resource("manifest.tsv"), StandardCharsets.US_ASCII);
        List<String> lines = manifest.lines().skip(1).toList();
        assertEquals(25, lines.size());
        return lines.stream().map(line -> {
            String[] row = line.split("\t");
            return DynamicTest.dynamicTest(row[0], () -> {
                byte[] expected = resource(row[0] + ".json");
                assertEquals(Integer.parseInt(row[1]), expected.length);
                assertEquals(row[2], HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(expected)));
                Fixture fixture = fixture(row[0]);
                assertArrayEquals(expected, SessionEntryCodec.encode(fixture.session(), fixture.entry(), CAP));
                assertEquals(fixture.entry(), SessionEntryCodec.decode(fixture.session(), expected, CAP));
            });
        });
    }

    @Test
    void minimalDocumentHasHandSpecifiedFullBytesAndNoLineFeed() {
        String msg = object(field("id", quote("m")), field("role", quote("USER")),
                field("content", array(object(field("kind", quote("TEXT")), field("text", quote("hello"))))),
                field("toolCalls", "[]"), field("inResponseTo", "null"), field("toolResultPayload", "null"),
                field("providerContinuation", "null"), field("toolResult", "null"), field("metadata", "[]"));
        String expected = object(field("schema", quote("compileflow-agent-session-entry/5")),
                field("sessionId", quote("s")), field("sequence", "1"), field("runId", quote("r")),
                field("createdAt", object(field("epochSecond", "0"), field("nano", "0"))), field("metadata", "[]"),
                field("message", msg));
        assertEquals(338, utf8(expected).length);
        assertArrayEquals(utf8(expected), resource("user-minimal.json"));
        byte[] output = SessionEntryCodec.encode(SESSION, fixture("user-minimal").entry(), 338);
        assertArrayEquals(utf8(expected), output);
        assertEquals('}', output[output.length - 1]);
        assertEquals(339L, (long) output.length + 1);
    }

    @Test
    void scopedContinuationRoundTripsWhileLegacyBytesRemainExact() {
        String raw = raw("assistant-continuation");
        String scoped = raw.replace("\"modelId\":null", "\"modelId\":\"model\"")
                .replace("\"payload\":\"\"", "\"payload\":\"\",\"routeFingerprint\":\"" + "a".repeat(64) + "\"");
        var entry = SessionEntryCodec.decode(SESSION, utf8(scoped), CAP);
        assertEquals(java.util.Optional.of("a".repeat(64)),
                entry.message().providerContinuation().orElseThrow().routeFingerprint());
        assertArrayEquals(utf8(scoped), SessionEntryCodec.encode(SESSION, entry, CAP));
        assertArrayEquals(utf8(raw), SessionEntryCodec.encode(SESSION, SessionEntryCodec.decode(SESSION, utf8(raw), CAP), CAP));
        assertThrows(SessionEntryCodecException.class, () -> SessionEntryCodec.decode(SESSION,
                utf8(scoped.replace("a".repeat(64), "invalid")), CAP));
    }

    @Test
    void acceptsReorderedFieldsAndMetadataWithoutInventingOrderSemantics() {
        byte[] reordered = resource("reader-reordered.json");
        Fixture expected = fixture("metadata-order");
        assertEquals(expected.entry(), SessionEntryCodec.decode(SESSION, reordered, CAP));
        assertArrayEquals(resource("metadata-order.json"),
                SessionEntryCodec.encode(SESSION, SessionEntryCodec.decode(SESSION, reordered, CAP), CAP));
        assertEquals(fixture("user-minimal").entry(), decode(" \n\t" + raw("user-minimal") + "\r "));
    }

    @Test
    void returnedArraysAndBorrowedInputsHaveNoRetainedAliases() {
        Fixture expected = fixture("user-embedded");
        byte[] first = SessionEntryCodec.encode(SESSION, expected.entry(), CAP);
        byte[] second = SessionEntryCodec.encode(SESSION, expected.entry(), CAP);
        assertNotSame(first, second);
        assertArrayEquals(first, second);
        Arrays.fill(first, (byte) 0);
        assertArrayEquals(resource("user-embedded.json"), second);
        byte[] borrowed = resource("user-embedded.json");
        var decoded = SessionEntryCodec.decode(SESSION, borrowed, CAP);
        Arrays.fill(borrowed, (byte) 0);
        assertEquals(expected.entry(), decoded);
        assertArrayEquals(resource("user-embedded.json"), SessionEntryCodec.encode(SESSION, decoded, CAP));
    }

    @Test
    void independentConcurrentCallsDoNotShareMutableState() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (String id : List.of("user-minimal", "exact-assistant", "tool-resources", "metadata-order")) {
                tasks.add(() -> {
                    Fixture expected = fixture(id);
                    byte[] bytes = resource(id + ".json");
                    for (int attempt = 0; attempt < 8; attempt++) {
                        assertArrayEquals(bytes, SessionEntryCodec.encode(expected.session(), expected.entry(), CAP));
                        assertEquals(expected.entry(), SessionEntryCodec.decode(expected.session(), bytes, CAP));
                    }
                    return null;
                });
            }
            for (var result : executor.invokeAll(tasks)) {
                result.get();
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
