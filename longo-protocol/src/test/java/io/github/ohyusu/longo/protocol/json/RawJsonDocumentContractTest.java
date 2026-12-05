package io.github.ohyusu.longo.protocol.json;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RawJsonDocumentContractTest {
    @Test
    void presenceTokenKindsAndMemberEncounterOrderArePreserved() {
        String raw = "{" + quote("null") + ":null," + quote("empty") + ":" + quote("") + "," + quote("text-number")
                + ":" + quote("1e400") + "," + quote("number") + ":1e400," + quote("true") + ":true," + quote("false")
                + ":false," + quote("array") + ":[null,{},[]]," + quote(" spaced key ") + ":" + quote(" value ") + "}";
        RawJsonValue.ObjectValue root = StrictJsonReader.read(utf8(raw), 1024).root();
        assertEquals(List.of("null", "empty", "text-number", "number", "true", "false", "array", " spaced key "),
                List.copyOf(root.members().keySet()));
        assertTrue(root.member("missing").isEmpty());
        assertTrue(root.member("spaced key").isEmpty());
        assertSame(RawJsonValue.NullValue.INSTANCE, root.member("null").orElseThrow());
        assertEquals("", assertInstanceOf(RawJsonValue.StringValue.class, root.member("empty").orElseThrow()).value());
        assertEquals("1e400",
                assertInstanceOf(RawJsonValue.StringValue.class, root.member("text-number").orElseThrow()).value());
        assertEquals("1e400",
                assertInstanceOf(RawJsonValue.NumberValue.class, root.member("number").orElseThrow()).lexeme());
        assertTrue(assertInstanceOf(RawJsonValue.BooleanValue.class, root.member("true").orElseThrow()).value());
        assertFalse(assertInstanceOf(RawJsonValue.BooleanValue.class, root.member("false").orElseThrow()).value());
        assertEquals(" value ",
                assertInstanceOf(RawJsonValue.StringValue.class, root.member(" spaced key ").orElseThrow()).value());
        List<RawJsonValue> elements =
                assertInstanceOf(RawJsonValue.ArrayValue.class, root.member("array").orElseThrow()).elements();
        assertEquals(3, elements.size());
        assertSame(RawJsonValue.NullValue.INSTANCE, elements.get(0));
        assertTrue(assertInstanceOf(RawJsonValue.ObjectValue.class, elements.get(1)).members().isEmpty());
        assertTrue(assertInstanceOf(RawJsonValue.ArrayValue.class, elements.get(2)).elements().isEmpty());
    }

    @Test
    void originalTransportBytesAreNotCanonicalizedOrAliased() {
        String slash = Character.toString(92);
        String raw = Character.toString(9) + "{ " + quote("z") + ":1.0, " + quote("a") + ":" + quote(slash + "u0061")
                + " }" + Character.toString(13) + Character.toString(10);
        byte[] input = utf8(raw);
        byte[] original = input.clone();
        RawJsonDocument document = StrictJsonReader.read(input, input.length);
        Arrays.fill(input, (byte) 0);
        assertArrayEquals(original, document.bytes());
        assertEquals(original.length, document.byteLength());
        byte[] returned = document.bytes();
        assertNotSame(returned, document.bytes());
        Arrays.fill(returned, (byte) 0);
        assertArrayEquals(original, document.bytes());
        assertEquals(List.of("z", "a"), List.copyOf(document.root().members().keySet()));
        assertEquals("a",
                assertInstanceOf(RawJsonValue.StringValue.class, document.root().member("a").orElseThrow()).value());
        assertEquals("1.0",
                assertInstanceOf(RawJsonValue.NumberValue.class, document.root().member("z").orElseThrow()).lexeme());
    }

    @Test
    void everyExposedContainerIsImmutable() {
        RawJsonValue.ObjectValue root = StrictJsonReader.read(utf8("{" + quote("a") + ":[{}]}"), 32).root();
        RawJsonValue.ArrayValue array = assertInstanceOf(RawJsonValue.ArrayValue.class, root.member("a").orElseThrow());
        RawJsonValue.ObjectValue nested = assertInstanceOf(RawJsonValue.ObjectValue.class, array.elements().get(0));
        assertThrows(UnsupportedOperationException.class, () -> root.members().put("new", nested));
        assertThrows(UnsupportedOperationException.class, () -> root.members().remove("a"));
        assertThrows(UnsupportedOperationException.class, () -> root
            .members()
            .entrySet()
            .iterator()
            .next()
            .setValue(nested));
        assertThrows(UnsupportedOperationException.class, () -> array.elements().add(root));
        assertThrows(UnsupportedOperationException.class, () -> array.elements().set(0, root));
        assertThrows(UnsupportedOperationException.class, () -> nested.members().put("new", root));
        assertEquals(List.of("a"), List.copyOf(root.members().keySet()));
        assertEquals(1, array.elements().size());
        assertTrue(nested.members().isEmpty());
    }

    @Test
    void documentsAndAllNestedKindsRedactDiagnosticStrings() {
        String key = "secret_member_canary_8391";
        String text = "secret_value_canary_8391";
        String number = "98391726983172698317269831726983172698317";
        String raw = "{" + quote(key) + ":[" + quote(text) + "," + number + ",true,false,null,{}]}";
        RawJsonDocument document = StrictJsonReader.read(utf8(raw), 1024);
        List<Object> inspected = new ArrayList<>();
        inspected.add(document);
        collect(document.root(), inspected);
        for (Object value : inspected) {
            String diagnostic = value.toString();
            assertFalse(diagnostic.contains(key));
            assertFalse(diagnostic.contains(text));
            assertFalse(diagnostic.contains(number));
        }
    }

    @Test
    void rawTreesAndDocumentPairsCannotBeConstructedThroughPublicConstructors() {
        for (Class<?> type :
                List.of(RawJsonDocument.class, RawJsonValue.ObjectValue.class, RawJsonValue.ArrayValue.class,
                        RawJsonValue.StringValue.class, RawJsonValue.NumberValue.class, RawJsonValue.BooleanValue.class,
                        WireDecodeException.class)) {
            assertTrue(Modifier.isFinal(type.getModifiers()), type.getSimpleName());
            for (var constructor : type.getDeclaredConstructors()) {
                assertFalse(Modifier.isPublic(constructor.getModifiers()), type.getSimpleName());
            }
        }
        assertTrue(RawJsonValue.class.isSealed());
    }

    @Test
    void independentConcurrentReadsDoNotShareCapsOrFailureState() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> small = workers.submit(() -> {
                await(start);
                for (int attempt = 0; attempt < 100; attempt++) {
                    assertArrayEquals(utf8("{}"), StrictJsonReader.read(utf8("{}"), 2).bytes());
                    WireDecodeException failure =
                            assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(utf8(" {}"), 2));
                    assertEquals(WireDecodeException.Reason.BYTE_LIMIT, failure.reason());
                }
            });
            Future<?> large = workers.submit(() -> {
                await(start);
                String text = "x".repeat(2048);
                byte[] body = utf8("{" + quote("future") + ":" + quote(text) + "}");
                for (int attempt = 0; attempt < 100; attempt++) {
                    RawJsonDocument parsed = StrictJsonReader.read(body, body.length);
                    assertEquals(text,
                            assertInstanceOf(RawJsonValue.StringValue.class,
                                    parsed.root().member("future").orElseThrow()).value());
                    assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(utf8("{"), 2));
                }
            });
            start.countDown();
            small.get(15, TimeUnit.SECONDS);
            large.get(15, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(15, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch start) {
        try {
            start.await();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Test synchronization was interrupted", failure);
        }
    }

    private static void collect(RawJsonValue value, List<Object> inspected) {
        inspected.add(value);
        if (value instanceof RawJsonValue.ObjectValue object) {
            object
                .members()
                .values()
                .forEach(child -> collect(child, inspected));
        } else if (value instanceof RawJsonValue.ArrayValue array) {
            array
                .elements()
                .forEach(child -> collect(child, inspected));
        }
    }

    private static String quote(String value) {
        return Character.toString(34) + value + Character.toString(34);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
