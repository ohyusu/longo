package io.github.ohyusu.longo.session.codec;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Collections;
import static io.github.ohyusu.longo.session.codec.SessionCodecFixtures.*;
import static io.github.ohyusu.longo.session.codec.SessionEntryCodecException.Reason.*;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class SessionEntryCodecCapacityTest {
    private static String repeatArray(String token, int count) {
        return count == 0 ? "[]" : "[" + token + ("," + token).repeat(count - 1) + "]";
    }

    private static String call(String input, String metadata) {
        return object(field("id", quote("c")), field("name", quote("tool")), field("inputKind", quote("JSON")),
                field("input", quote(input)), field("metadata", metadata));
    }

    private static String callsEntry(String calls) {
        return replace(replace(raw("user-minimal"), field("role", quote("USER")), field("role", quote("ASSISTANT"))),
                field("toolCalls", "[]"), field("toolCalls", calls));
    }

    private static String embeddedEntry(String base64) {
        String part = object(field("kind", quote("RESOURCE")), field("resourceKind", quote("EMBEDDED")),
                field("mediaType", quote("application/octet-stream")), field("name", "null"),
                field("data", quote(base64)));
        String base = raw("user-minimal");
        String original = array(object(field("kind", quote("TEXT")), field("text", quote("hello"))));
        return replace(base, field("content", original), field("content", array(part)));
    }

    @Test
    void exactCompleteByteCapsIncludeWhitespaceAndEscaping() {
        for (String id : List.of("user-minimal", "escapes", "exact-assistant", "tool-resources")) {
            Fixture fixture = fixture(id);
            byte[] expected = resource(id + ".json");
            int n = expected.length;
            assertArrayEquals(expected, SessionEntryCodec.encode(fixture.session(), fixture.entry(), n));
            assertArrayEquals(expected, SessionEntryCodec.encode(fixture.session(), fixture.entry(), n + 1));
            error(assertThrows(SessionEntryCodecException.class, () -> SessionEntryCodec.encode(fixture.session(),
                            fixture.entry(), n - 1)), ENTRY_TOO_LARGE);
            assertEquals(fixture.entry(), SessionEntryCodec.decode(fixture.session(), expected, n));
            rejects(fixture.session(), expected, n - 1, ENTRY_TOO_LARGE);
        }
        byte[] padded = utf8(" " + raw("user-minimal") + " ");
        assertEquals(340, padded.length);
        assertEquals(fixture("user-minimal").entry(), SessionEntryCodec.decode(SESSION, padded, 340));
        rejects(SESSION, padded, 339, ENTRY_TOO_LARGE);
        error(assertThrows(SessionEntryCodecException.class, () -> SessionEntryCodec.encode(SESSION,
                        fixture("user-minimal").entry(), 0)), ENTRY_TOO_LARGE);
        rejects(SESSION, utf8("not json"), 1, ENTRY_TOO_LARGE);
    }

    @Test
    void contentAndCallCountsAreBoundedWithoutInventingCallIdentityUniqueness() {
        String part = object(field("kind", quote("TEXT")), field("text", quote("")));
        String base = raw("user-minimal");
        String original = array(object(field("kind", quote("TEXT")), field("text", quote("hello"))));
        String validParts = replace(base, field("content", original), field("content", repeatArray(part, 256)));
        assertEquals(256, decode(validParts).message().content().size());
        rejects(replace(base, field("content", original), field("content", repeatArray(part, 257))),
                INVALID_RETAINED_ENTRY);
        String invocation = call("", "[]");
        assertEquals(4096, decode(callsEntry(repeatArray(invocation, 4096))).message().toolCalls().size());
        rejects(callsEntry(repeatArray(invocation, 4097)), INVALID_RETAINED_ENTRY);
        String tool = raw("fact-SUCCEEDED-NOT_APPLICABLE-CONTINUE");
        assertEquals(256,
                decode(replace(tool, field("parts", array(part)), field("parts", repeatArray(part, 256))))
                    .message()
                    .toolResultPayload()
                    .orElseThrow()
                    .parts()
                    .size());
        rejects(replace(tool, field("parts", array(part)), field("parts", repeatArray(part, 257))),
                INVALID_RETAINED_ENTRY);
    }

    @Test
    void metadataCountAndAggregateUseOriginalUtf16Units() {
        String base = raw("user-minimal");
        String[] entries =
                IntStream
            .range(0, 128)
            .mapToObj(i -> metadata(quote("k" + i), quote("")))
            .toArray(String[]::new);
        String valid = replace(base, field("metadata", "[]"), field("metadata", array(entries)));
        assertEquals(128, decode(valid).metadata().size());
        String tooMany = array(entries).replace("]", "," + metadata(quote("overflow"), quote("")) + "]");
        rejects(replace(base, field("metadata", "[]"), field("metadata", tooMany)), INVALID_RETAINED_ENTRY);
        String[] aggregate = IntStream
            .range(0, 8)
            .mapToObj(i -> metadata(quote(String.valueOf((char) ('a' + i))), quote("v".repeat(8191))))
            .toArray(String[]::new);
        String exact = replace(base, field("metadata", "[]"), field("metadata", array(aggregate)));
        assertEquals(65536,
                decode(exact)
                    .metadata()
                    .entrySet()
                    .stream()
                    .mapToInt(e -> e.getKey().length() + e.getValue().length())
                    .sum());
        aggregate[0] = metadata(quote("a"), quote("v".repeat(8192)));
        rejects(replace(base, field("metadata", "[]"), field("metadata", array(aggregate))), INVALID_RETAINED_ENTRY);
        String keyBoundary = array(metadata(quote("k".repeat(256)), quote("v".repeat(8192))));
        assertEquals(1, decode(replace(base, field("metadata", "[]"), field("metadata", keyBoundary)))
                    .metadata()
                    .size());
    }

    @Test
    void nonContentFieldsKeepTheirExistingUnitsAndExactNormalizationDomains() {
        String base = raw("user-minimal");
        String session = "s".repeat(160);
        String scoped = replace(base, field("sessionId", quote("s")), field("sessionId", quote(session)));
        assertNotNull(SessionEntryCodec.decode(SessionId.of(session), utf8(scoped), CAP));
        for (String name : List.of("runId", "id")) {
            String old = name.equals("runId") ? "r" : "m";
            assertNotNull(decode(replace(base, field(name, quote(old)), field(name, quote("x".repeat(160))))));
            rejects(replace(base, field(name, quote(old)), field(name, quote("x".repeat(161)))), INVALID_RETAINED_ENTRY);
        }
        String calls = callsEntry(array(call("x".repeat(1_048_576), "[]")));
        assertEquals(1_048_576, decode(calls).message().toolCalls().get(0).input().raw().length());
        rejects(callsEntry(array(call("x".repeat(1_048_577), "[]"))), INVALID_RETAINED_ENTRY);
        String ordinaryCall = callsEntry(array(call("", "[]")));
        assertNotNull(
                decode(replace(ordinaryCall, field("name", quote("tool")), field("name", quote("n".repeat(128))))));
        rejects(replace(ordinaryCall, field("name", quote("tool")), field("name", quote("n".repeat(129)))),
                INVALID_RETAINED_ENTRY);
        String cont = raw("assistant-continuation");
        for (String[] bound : List.of(new String[] {"providerId", "p", "64"}, new String[] {"protocol", "q", "128"})) {
            int max = Integer.parseInt(bound[2]);
            assertNotNull(
                    decode(replace(cont, field(bound[0], quote(bound[1])), field(bound[0], quote("x".repeat(max))))));
            rejects(replace(cont, field(bound[0], quote(bound[1])), field(bound[0], quote("x".repeat(max + 1)))),
                    INVALID_RETAINED_ENTRY);
        }
        assertNotNull(decode(replace(cont, field("modelId", "null"), field("modelId", quote("m".repeat(256))))));
        rejects(replace(cont, field("modelId", "null"), field("modelId", quote("m".repeat(257)))),
                INVALID_RETAINED_ENTRY);
        rejects(replace(cont, field("modelId", "null"), field("modelId", quote(""))), INVALID_RETAINED_ENTRY);
        String opaque = replace(cont, field("payload", quote("")), field("payload", quote("x".repeat(4_194_304))));
        assertEquals(4_194_304, decode(opaque).message().providerContinuation().orElseThrow().payload().length());
        rejects(replace(cont, field("payload", quote("")), field("payload", quote("x".repeat(4_194_305)))),
                INVALID_RETAINED_ENTRY);
        String fact = raw("fact-KNOWN_FAILURE-NOT_APPLICABLE-CONTINUE");
        assertNotNull(
                decode(replace(fact, field("toolName", quote("tool")), field("toolName", quote("n".repeat(256))))));
        rejects(replace(fact, field("toolName", quote("tool")), field("toolName", quote("n".repeat(257)))),
                INVALID_RETAINED_ENTRY);
        assertNotNull(
                decode(replace(fact, field("errorCode", quote("failure")), field("errorCode", quote("e".repeat(128))))));
        rejects(replace(fact, field("errorCode", quote("failure")), field("errorCode", quote("e".repeat(129)))),
                INVALID_RETAINED_ENTRY);
    }

    @Test
    void contentWideAndBlankGapsAreDistinctFromTargetDomainFailures() {
        String pair = units(0xD83D, 0xDE00);
        String owned = raw("user-provider");
        for (String[] bound :
                List.of(new String[] {"name", " n ", "1024"}, new String[] {"providerId", " ", "256"},
                        new String[] {"resourceId", "  ", "1024"})) {
            int max = Integer.parseInt(bound[2]);
            assertNotNull(
                    decode(replace(owned, field(bound[0], quote(bound[1])), field(bound[0], quote("x".repeat(max))))));
            String wide = replace(owned, field(bound[0], quote(bound[1])), field(bound[0], quote(pair.repeat(max))));
            rejects(wide, CONTENT_REPRESENTATION_UNAVAILABLE);
            rejects(replace(owned, field(bound[0], quote(bound[1])), field(bound[0], quote(pair.repeat(max + 1)))),
                    INVALID_RETAINED_ENTRY);
            rejects(replace(owned, field(bound[0], quote(bound[1])), field(bound[0], quote(""))), INVALID_RETAINED_ENTRY);
        }
        rejects(replace(owned, field("name", quote(" n ")), field("name", quote(units(0)))),
                CONTENT_REPRESENTATION_UNAVAILABLE);
        assertNotNull(decode(replace(owned, field("name", quote(" n ")), field("name", quote(units(0x0085))))));
        assertNotNull(decode(replace(owned, field("name", quote(" n ")), field("name", quote(units(0x00A0))))));
        assertNotNull(decode(replace(owned, field("name", quote(" n ")), field("name", quote(units(0xFEFF))))));
        String structured = raw("tool-structured-only");
        String old = field("structuredJson", quote("  {\"n\":1e400,\"z\":-0}  "));
        String wide = replace(structured, old, field("structuredJson", units(34) + pair.repeat(2_097_153) + units(34)));
        rejects(wide, CONTENT_REPRESENTATION_UNAVAILABLE);
        rejects(replace(structured, old, field("structuredJson", quote("x".repeat(4_194_305)))), INVALID_RETAINED_ENTRY);
        String tool = raw("fact-SUCCEEDED-NOT_APPLICABLE-CONTINUE");
        rejects(replace(tool, field("text", quote("")), field("text", units(34) + pair.repeat(2_097_153) + units(34))),
                CONTENT_REPRESENTATION_UNAVAILABLE);
    }

    @Test
    void fullTextCapacityIsSeparateFromPublicMaterialAndEntryBytes() {
        String ascii = "x".repeat(4_194_304);
        var entry = textEntryValue(ascii);
        byte[] encoded = SessionEntryCodec.encode(SESSION, entry, CAP);
        assertEquals(338 - 5 + 4_194_304, encoded.length);
        assertEquals(entry, SessionEntryCodec.decode(SESSION, encoded, CAP));
        String pair = units(0xD83D, 0xDE00);
        // Encode actual UTF8 here: escaped-pair spelling would impose 12 bytes per scalar instead of four.
        String quotedWide = units(34) + pair.repeat(4_194_304) + units(34);
        String wide = textEntry(quotedWide);
        byte[] raw = utf8(wide);
        assertEquals(338 - 5 + 16_777_216, raw.length);
        rejects(SESSION, raw, CAP, CONTENT_REPRESENTATION_UNAVAILABLE);
        rejects(textEntry(quote("x".repeat(4_194_305))), INVALID_RETAINED_ENTRY);
    }

    @Test
    void entryBudgetRejectsAnEmbeddedResourceBeforeCopyingItsBytes() {
        var counter = ManagementFactory.getThreadMXBean();
        Assumptions.assumeTrue(counter instanceof ThreadMXBean);
        var allocations = (ThreadMXBean) counter;
        Assumptions.assumeTrue(
                allocations.isThreadAllocatedMemorySupported() && allocations.isThreadAllocatedMemoryEnabled());

        var resource = binary(new byte[4 * 1_048_576], null);
        var message = entry(message(MessageRole.USER, List.of(MessageContent.resource(resource))));
        SessionEntryCodec.encode(SESSION, textEntryValue("warmup"), 1024);
        long before = allocations.getCurrentThreadAllocatedBytes();
        var rejected = assertThrows(SessionEntryCodecException.class,
                () -> SessionEntryCodec.encode(SESSION, message, 1024));
        long allocated = allocations.getCurrentThreadAllocatedBytes() - before;
        error(rejected, ENTRY_TOO_LARGE);
        assertTrue(allocated < resource.byteLength(), () -> "Rejected attachment allocated " + allocated + " bytes");
    }

    @Test
    void oneActualSixteenMiBEmbeddedResourceHasExactBase64AndRoundTrips() {
        byte[] raw = new byte[16_777_216];
        var descriptor = binary(raw, null);
        var entry = entry(message(MessageRole.USER, List.of(MessageContent.resource(descriptor))));
        byte[] encoded = SessionEntryCodec.encode(SESSION, entry, CAP);
        String empty = embeddedEntry("");
        int marker = empty.indexOf(field("data", quote(""))) + field("data", "").length() + 1;
        byte[] prefix = utf8(empty.substring(0, marker));
        byte[] suffix = utf8(empty.substring(marker));
        int base64Length = 22_369_624;
        assertEquals(prefix.length + base64Length + suffix.length, encoded.length);
        assertArrayEquals(prefix, Arrays.copyOfRange(encoded, 0, prefix.length));
        assertArrayEquals(suffix, Arrays.copyOfRange(encoded, prefix.length + base64Length, encoded.length));
        for (int i = prefix.length; i < prefix.length + base64Length - 2; i++) {
            if (encoded[i] != 'A') {
                fail("Independent zero-byte Base64 differs at offset " + i);
            }
        }
        assertEquals('=', encoded[prefix.length + base64Length - 2]);
        assertEquals('=', encoded[prefix.length + base64Length - 1]);
        assertEquals(entry, SessionEntryCodec.decode(SESSION, encoded, CAP));
    }

    @Test
    void binaryAboveSixteenMiBIsInvalidEvenWithEnoughEntryBudget() {
        // 16,777,217 zero bytes: 5,592,405 complete groups plus two bytes -> 22,369,624 chars, one '='.
        String tooLargeData = "A".repeat(22_369_623) + "=";
        String raw = embeddedEntry(tooLargeData);
        assertTrue(utf8(raw).length < CAP);
        rejects(raw, INVALID_RETAINED_ENTRY);
    }

    @Test
    void referenceUriRetainsLexicalFormWithoutAnInventedSmallCap() {
        String uri = "urn:example:" + "a".repeat(9000) + "%2f";
        String raw = replace(raw("context-reference"), field("uri", quote("https://example.test/路径?a=%2f")),
                field("uri", quote(uri)));
        ResourceDescriptor.Reference descriptor = (ResourceDescriptor.Reference) ((MessageContent.Resource) decode(raw)
            .message()
            .content()
            .get(0))
            .descriptor();
        assertEquals(uri, descriptor.uri().toString());
    }

    @Test
    void validMetadataHeavyCallsMayExceedTheLegacyOneMillionTokenLimit() {
        String[] entries =
                IntStream
            .range(0, 128)
            .mapToObj(i -> metadata(quote("k" + i), quote("")))
            .toArray(String[]::new);
        String invocation = call("", array(entries));
        String raw = callsEntry(repeatArray(invocation, 4096));
        assertTrue(utf8(raw).length < CAP);
        // Each entry alone has START_OBJECT, two names, two values, END_OBJECT: >3 million tokens.
        assertTrue(4096L * 128 * 6 > 1_000_000L);
        var decoded = decode(raw);
        assertEquals(4096, decoded.message().toolCalls().size());
        assertEquals(128, decoded.message().toolCalls().get(4095).metadata().size());
    }

    @Test
    void repeatedResourcesAndLargeProvenanceAreChargedAsActualFullRecords() {
        ResourceDescriptor.Embedded shared = binary(new byte[1_048_576], null);
        var repeated =
                entry(message(MessageRole.USER, Collections.nCopies(256, MessageContent.resource(shared))));
        error(assertThrows(SessionEntryCodecException.class, () -> SessionEntryCodec.encode(SESSION, repeated, 1024)),
                ENTRY_TOO_LARGE);
        error(assertThrows(SessionEntryCodecException.class, () -> SessionEntryCodec.encode(SESSION, repeated, CAP)),
                ENTRY_TOO_LARGE);
        String[] entries = IntStream
            .range(0, 8)
            .mapToObj(i -> metadata(quote(String.valueOf((char) ('a' + i))), quote(units(1).repeat(8191))))
            .toArray(String[]::new);
        String raw = replace(raw("user-minimal"), field("metadata", "[]"), field("metadata", array(entries)));
        assertTrue(utf8(raw).length > 4_096);
        var decoded = decode(raw);
        assertArrayEquals(utf8(raw), SessionEntryCodec.encode(SESSION, decoded, utf8(raw).length));
    }
}
