package io.github.ohyusu.longo.session.codec;

import io.github.ohyusu.longo.api.tool.ToolInput;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.function.Executable;
import static io.github.ohyusu.longo.session.codec.SessionCodecFixtures.*;
import static io.github.ohyusu.longo.session.codec.SessionEntryCodecException.Reason.*;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SessionEntryCodecStrictTest {
    @Test
    void configurationAndSevenReasonSurfaceAreExplicitAndRedacted() {
        assertEquals(7, SessionEntryCodecException.Reason.values().length);
        assertEquals("compileflow-agent-session-entry/5", SessionEntryCodec.SCHEMA);
        assertEquals(CAP, SessionEntryCodec.MAX_ENTRY_BYTES);
        byte[] valid = resource("user-minimal.json");
        for (int cap : new int[] {-1, CAP + 1, Integer.MAX_VALUE}) {
            rejects(SESSION, valid, cap, INVALID_CONFIGURATION);
            error(assertThrows(SessionEntryCodecException.class, () -> SessionEntryCodec.encode(SESSION,
                            fixture("user-minimal").entry(), cap)), INVALID_CONFIGURATION);
        }
        rejects(null, valid, CAP, INVALID_CONFIGURATION);
        rejects(SESSION, null, CAP, INVALID_CONFIGURATION);
        error(assertThrows(SessionEntryCodecException.class, () -> SessionEntryCodec.encode(null,
                        fixture("user-minimal").entry(), CAP)), INVALID_CONFIGURATION);
        error(assertThrows(SessionEntryCodecException.class, () -> SessionEntryCodec.encode(SESSION, null, CAP)),
                INVALID_CONFIGURATION);
        rejects(SESSION, new byte[0], 0, INVALID_RETAINED_ENTRY);
        rejects(SESSION, valid, 0, ENTRY_TOO_LARGE);
        String unsupported = replace(raw("user-minimal"), quote(SessionEntryCodec.SCHEMA), quote("private-secret/99"));
        rejects(unsupported, UNSUPPORTED_SCHEMA);
        rejects(SessionId.of("other"), valid, CAP, SESSION_MISMATCH);
    }

    @Test
    void strictJsonRejectsExtensionsTrailingValuesAndNonObjectRoots() {
        String valid = raw("user-minimal");
        List<String> invalid = new ArrayList<>(List.of("", " ", "null", "[]", "true", "42", quote("entry"), valid + "{}",
                valid + " trailing-secret", "/* comment */" + valid, "// comment\n" + valid,
                valid.substring(0, valid.length() - 1) + ",}", valid.substring(0, valid.length() - 1),
                replace(valid, quote("sequence"), "sequence"), replace(valid, quote("s"), "'s'"),
                replace(valid, field("sequence", "1"), field("sequence", "NaN")),
                replace(valid, field("sequence", "1"), field("sequence", "Infinity")),
                replace(valid, field("toolCalls", "[]"), field("toolCalls", "[,]"))));
        invalid.add(textEntry("\"raw" + units(1) + "control\""));
        invalid.add(textEntry("\"bad" + units(92) + "x41\""));
        invalid.add(valid + units(0xFEFF));
        invalid.add(units(0x0085) + valid);
        for (String value : invalid) {
            rejects(value, INVALID_RETAINED_ENTRY);
        }
        assertEquals(fixture("user-minimal").entry(), decode(" \t\r\n" + valid + "\n"));
        assertEquals(textEntryValue(units(0)), decode(textEntry(quote(units(0)))));
    }

    @Test
    void strictByteReaderRejectsBomEncodingDetectionAndMalformedUtf8() {
        byte[] valid = resource("user-minimal.json");
        byte[] bom = new byte[valid.length + 3];
        bom[0] = (byte) 0xEF;
        bom[1] = (byte) 0xBB;
        bom[2] = (byte) 0xBF;
        System.arraycopy(valid, 0, bom, 3, valid.length);
        rejects(SESSION, bom, CAP, INVALID_RETAINED_ENTRY);
        rejects(SESSION, raw("user-minimal").getBytes(StandardCharsets.UTF_16BE), CAP, INVALID_RETAINED_ENTRY);
        rejects(SESSION, raw("user-minimal").getBytes(StandardCharsets.UTF_16LE), CAP, INVALID_RETAINED_ENTRY);
        for (byte[] bad :
                List.of(new byte[] {(byte) 0xC0, (byte) 0xAF}, new byte[] {(byte) 0xE0, (byte) 0x80, (byte) 0x80},
                        new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80},
                        new byte[] {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, new byte[] {(byte) 0x80},
                        new byte[] {(byte) 0xE2, (byte) 0x82})) {
            byte[] prefix = utf8(textEntry(quote("MARKER")));
            int marker = new String(prefix, StandardCharsets.UTF_8).indexOf("MARKER");
            byte[] joined = new byte[prefix.length - 6 + bad.length];
            System.arraycopy(prefix, 0, joined, 0, marker);
            System.arraycopy(bad, 0, joined, marker, bad.length);
            System.arraycopy(prefix, marker + 6, joined, marker + bad.length, prefix.length - marker - 6);
            rejects(SESSION, joined, CAP, INVALID_RETAINED_ENTRY);
        }
    }

    @Test
    void closedShapesRejectMissingExtraNullAndDecodedDuplicates() {
        String base = raw("user-minimal");
        List<String> invalid = List.of(replace(base, field("schema", quote(SessionEntryCodec.SCHEMA)) + ",", ""),
                replace(base, field("schema", quote(SessionEntryCodec.SCHEMA)), field("schema", "null")),
                replace(base, field("runId", quote("r")), field("runId", "null")),
                replace(base, field("metadata", "[]") + ",", ""),
                replace(base, field("metadata", "[]"), field("metadata", "{}")),
                replace(base, field("toolResult", "null") + ",", ""),
                replace(base, field("toolCalls", "[]"), field("toolCalls", "null")),
                replace(base, field("content", "["), field("content", "[null,")),
                replace(base, field("nano", "0"), field("nano", "0") + "," + field("extra", "0")),
                replace(base, field("kind", quote("TEXT")),
                        field("kind", quote("TEXT")) + "," + field("data", quote(""))),
                "{" + field("unexpected-secret", "0") + "," + base.substring(1),
                "{" + field("schema", quote(SessionEntryCodec.SCHEMA)) + "," + base.substring(1));
        for (String value : invalid) {
            rejects(value, INVALID_RETAINED_ENTRY);
        }
        String escapedSchema = units(34, 92) + "u0073chema" + units(34);
        rejects("{" + escapedSchema + ":" + quote(SessionEntryCodec.SCHEMA) + "," + base.substring(1),
                INVALID_RETAINED_ENTRY);
        String badName = units(34, 92) + "uD800" + units(34);
        rejects("{" + badName + ":0," + base.substring(1), INVALID_RETAINED_ENTRY);
        rejects(replace(base, quote("runId"), quote(units(0xD83D, 0xDE00))), INVALID_RETAINED_ENTRY);
        rejects(replace(raw("assistant-calls"), field("inputKind", quote("JSON")) + ",", ""), INVALID_RETAINED_ENTRY);
        rejects(replace(raw("assistant-continuation"), field("modelId", "null") + ",", ""), INVALID_RETAINED_ENTRY);
        rejects(replace(raw("user-provider"), field("name", quote(" n ")) + ",", ""), INVALID_RETAINED_ENTRY);
        rejects(replace(raw("fact-SUCCEEDED-NOT_APPLICABLE-CONTINUE"), field("admission", quote("NOT_APPLICABLE")) + ",",
                        ""), INVALID_RETAINED_ENTRY);
        String expiry = object(field("epochSecond", "-1"), field("nano", "123456789"));
        rejects(replace(raw("context-reference"), "," + field("expiresAt", expiry), ""), INVALID_RETAINED_ENTRY);
    }

    @Test
    void exactTextRequiresCanonicalCapsuleOnlyForMalformedUnits() {
        for (String bad : List.of("", "AEE=", "AA==", "2AA", "2AA==", "2AB=", "2AA=\n", "-AA=", "2A=A")) {
            rejects(textEntry(capsule(bad)), INVALID_RETAINED_ENTRY);
        }
        String valid = capsule("2AA=");
        rejects(textEntry(replace(valid, quote("utf16be"), quote("UTF16BE"))), INVALID_RETAINED_ENTRY);
        rejects(textEntry(replace(valid, field("data", quote("2AA=")), field("data", "null"))), INVALID_RETAINED_ENTRY);
        rejects(textEntry(
                        replace(valid, field("data", quote("2AA=")),
                                field("data", quote("2AA=")) + "," + field("extra", "0"))), INVALID_RETAINED_ENTRY);
        rejects(textEntry(
                        replace(valid, field("data", quote("2AA=")),
                                field("data", quote("2AA=")) + "," + field("encoding", quote("utf16be")))),
                INVALID_RETAINED_ENTRY);
        rejects(textEntry(quote(lone(0))), INVALID_RETAINED_ENTRY);
        rejects(textEntry(quote(units(0xDC00))), INVALID_RETAINED_ENTRY);
        rejects(textEntry(quote(lone(0) + "x")), INVALID_RETAINED_ENTRY);
        assertEquals(textEntryValue(lone(0)), decode(textEntry(valid)));
        assertEquals(textEntryValue(units(0xD83D, 0xDE00)), decode(textEntry(quote(units(0xD83D, 0xDE00)))));
        assertEquals(textEntryValue(units(0xFEFF)), decode(textEntry(quote(units(0xFEFF)))));
        assertEquals(textEntryValue("{encoding:utf16be,data:2AA=}"),
                decode(textEntry(quote("{encoding:utf16be,data:2AA=}"))));
        String calls = raw("assistant-calls");
        String freeForm = replace(calls, field("input", quote("")), field("input", capsule("2AA=")));
        assertEquals(lone(0), decode(freeForm).message().toolCalls().get(1).input().raw());
        assertInstanceOf(ToolInput.FreeForm.class,
                decode(freeForm).message().toolCalls().get(1).input());
        String jsonRaw = replace(calls, field("input", quote(" {\"n\":1e400} ")), field("input", quote("not JSON")));
        assertEquals("not JSON", decode(jsonRaw).message().toolCalls().get(0).input().raw());
    }

    @Test
    void integersAndInstantRangeDoNotNormalizeLexemesOrNanoseconds() {
        String base = raw("user-minimal");
        for (String number :
                List.of("0", "-0", "-1", "01", "+1", "1.0", "1e0", "9223372036854775808", "-9223372036854775809",
                        "123456789012345678901", units(0x0661), "null", quote("1"))) {
            rejects(replace(base, field("sequence", "1"), field("sequence", number)), INVALID_RETAINED_ENTRY);
        }
        for (String number : List.of("-0", "0.0", "0e0", "31556889864403200", "-31557014167219201")) {
            rejects(replace(base, field("epochSecond", "0"), field("epochSecond", number)), INVALID_RETAINED_ENTRY);
        }
        for (String number : List.of("-1", "1000000000", "-0", "0.0", "0e0", "2147483648")) {
            rejects(replace(base, field("nano", "0"), field("nano", number)), INVALID_RETAINED_ENTRY);
        }
        assertEquals(Instant.ofEpochSecond(-1, 999999999),
                decode(
                        replace(replace(base, field("epochSecond", "0"), field("epochSecond", "-1")), field("nano", "0"),
                                field("nano", "999999999")))
                    .createdAt());
    }

    @Test
    void normalizedIdentityAndMetadataAreValidatedWithoutRepair() {
        String base = raw("user-minimal");
        for (String id : List.of("", " s", "s ", "x".repeat(161), units(0))) {
            rejects(replace(base, field("sessionId", quote("s")), field("sessionId", quote(id))), INVALID_RETAINED_ENTRY);
        }
        for (String key : List.of("", " k", "k ", "k".repeat(257))) {
            String entries = array(metadata(quote(key), quote("v")));
            rejects(replace(base, field("metadata", "[]"), field("metadata", entries)), INVALID_RETAINED_ENTRY);
        }
        String duplicate =
                array(metadata(quote("a"), quote("first")),
                        metadata(units(34, 92) + "u0061" + units(34), quote("second")));
        rejects(replace(base, field("metadata", "[]"), field("metadata", duplicate)), INVALID_RETAINED_ENTRY);
        String loneDuplicate = array(metadata(capsule("2AA="), quote("a")), metadata(capsule("2AA="), quote("b")));
        rejects(replace(base, field("metadata", "[]"), field("metadata", loneDuplicate)), INVALID_RETAINED_ENTRY);
        String valueTooLong = array(metadata(quote("k"), quote("x".repeat(8193))));
        rejects(replace(base, field("metadata", "[]"), field("metadata", valueTooLong)), INVALID_RETAINED_ENTRY);
        String noValue = array(object(field("key", quote("k"))));
        rejects(replace(base, field("metadata", "[]"), field("metadata", noValue)), INVALID_RETAINED_ENTRY);
        String nullValue = array(metadata(quote("k"), "null"));
        rejects(replace(base, field("metadata", "[]"), field("metadata", nullValue)), INVALID_RETAINED_ENTRY);
    }

    @Test
    void roleAndFactLawsRejectLossyOrContradictoryShapes() {
        String base = raw("user-minimal");
        rejects(replace(base, field("role", quote("USER")), field("role", quote("OTHER"))), INVALID_RETAINED_ENTRY);
        rejects(replace(base, field("role", quote("USER")), field("role", quote("TOOL"))), INVALID_RETAINED_ENTRY);
        rejects(replace(base, field("inResponseTo", "null"), field("inResponseTo", quote("c"))), INVALID_RETAINED_ENTRY);
        rejects(replace(base,
                        field("content", array(object(field("kind", quote("TEXT")), field("text", quote("hello"))))),
                        field("content", "[]")), INVALID_RETAINED_ENTRY);
        rejects(replace(raw("user-provider"), field("role", quote("USER")), field("role", quote("SYSTEM"))),
                INVALID_RETAINED_ENTRY);
        rejects(replace(raw("assistant-calls"), field("role", quote("ASSISTANT")), field("role", quote("USER"))),
                INVALID_RETAINED_ENTRY);
        rejects(replace(raw("assistant-continuation"), field("role", quote("ASSISTANT")),
                        field("role", quote("CONTEXT"))), INVALID_RETAINED_ENTRY);
        String tool = raw("fact-SUCCEEDED-NOT_APPLICABLE-CONTINUE");
        rejects(replace(tool, field("content", "[]"),
                        field("content", array(object(field("kind", quote("TEXT")), field("text", quote("discard-me")))))),
                INVALID_RETAINED_ENTRY);
        rejects(replace(tool, field("inResponseTo", quote("c")), field("inResponseTo", "null")), INVALID_RETAINED_ENTRY);
        String payload = object(field("parts", array(object(field("kind", quote("TEXT")), field("text", quote(""))))),
                field("structuredJson", "null"));
        rejects(replace(tool, field("toolResultPayload", payload), field("toolResultPayload", "null")),
                INVALID_RETAINED_ENTRY);
        String fact = object(field("toolName", quote("tool")), field("outcome", quote("SUCCEEDED")),
                field("admission", quote("NOT_APPLICABLE")), field("disposition", quote("CONTINUE")),
                field("errorCode", quote("")), field("admissionCode", quote("")));
        rejects(replace(tool, field("toolResult", fact), field("toolResult", "null")), INVALID_RETAINED_ENTRY);
        rejects(replace(tool, field("errorCode", quote("")), field("errorCode", quote("unexpected"))),
                INVALID_RETAINED_ENTRY);
        rejects(replace(tool, field("admissionCode", quote("")), field("admissionCode", quote("unexpected"))),
                INVALID_RETAINED_ENTRY);
        rejects(replace(tool, field("outcome", quote("SUCCEEDED")), field("outcome", quote("UNKNOWN"))),
                INVALID_RETAINED_ENTRY);
        String failure = raw("fact-KNOWN_FAILURE-NOT_APPLICABLE-CONTINUE");
        rejects(replace(failure, field("errorCode", quote("failure")), field("errorCode", quote(" \t"))),
                INVALID_RETAINED_ENTRY);
        rejects(replace(failure, field("admission", quote("NOT_APPLICABLE")), field("admission", quote("ACCEPTED"))),
                INVALID_RETAINED_ENTRY);
        rejects(replace(failure, field("outcome", quote("KNOWN_FAILURE")), field("outcome", quote("UNKNOWN"))),
                INVALID_RETAINED_ENTRY);
        String rejected = raw("fact-SUCCEEDED-REJECTED-STOP");
        rejects(replace(rejected, field("disposition", quote("STOP")), field("disposition", quote("CONTINUE"))),
                INVALID_RETAINED_ENTRY);
        rejects(replace(rejected, field("admissionCode", quote("rejected")), field("admissionCode", quote(" "))),
                INVALID_RETAINED_ENTRY);
    }

    @Test
    void resourceAndPayloadGrammarRetainsNarrowAuthority() {
        String embedded = raw("user-embedded");
        for (String spelling : List.of("AA", "AB==", "AAA", "AAB=", "AA==\n", "-A==")) {
            rejects(replace(embedded, field("data", quote("AA==")), field("data", quote(spelling))),
                    INVALID_RETAINED_ENTRY);
        }
        rejects(replace(embedded, field("data", quote("")), field("data", capsule("2AA="))), INVALID_RETAINED_ENTRY);
        rejects(replace(embedded, field("mediaType", quote("application/octet-stream")),
                        field("mediaType", quote("Application/Octet-Stream"))), INVALID_RETAINED_ENTRY);
        rejects(replace(raw("context-reference"), field("uri", quote("https://example.test/路径?a=%2f")),
                        field("uri", quote("relative/path"))), INVALID_RETAINED_ENTRY);
        rejects(replace(raw("context-reference"), field("uri", quote("https://example.test/路径?a=%2f")),
                        field("uri", quote("https://example.test/a b"))), INVALID_RETAINED_ENTRY);
        String owned = object(field("kind", quote("RESOURCE")), field("resourceKind", quote("PROVIDEROWNED")),
                field("mediaType", quote("image/png")), field("name", "null"), field("providerId", quote("p")),
                field("resourceId", quote("r")));
        String structured = raw("tool-structured-only");
        rejects(replace(structured, field("parts", "[]"), field("parts", array(owned))), INVALID_RETAINED_ENTRY);
        String existing = field("structuredJson", quote("  {\"n\":1e400,\"z\":-0}  "));
        rejects(replace(structured, existing, field("structuredJson", "null")), INVALID_RETAINED_ENTRY);
        rejects(replace(structured, existing, field("structuredJson", quote(""))), INVALID_RETAINED_ENTRY);
        assertEquals("not JSON",
                decode(replace(structured, existing, field("structuredJson", quote("not JSON"))))
                    .message()
                    .toolResultPayload()
                    .orElseThrow()
                    .structuredJson()
                    .orElseThrow());
    }

    @Test
    void validCarrierGapsNeverHideLaterInvalidFieldsOrSessionMismatch() {
        String gap = replace(raw("user-provider"), field("name", quote(" n ")), field("name", quote(" ")));
        rejects(gap, CONTENT_REPRESENTATION_UNAVAILABLE);
        rejects(replace(gap, field("resourceId", quote("  ")), field("resourceId", quote(""))), INVALID_RETAINED_ENTRY);
        rejects(gap + "{}", INVALID_RETAINED_ENTRY);
        rejects(replace(gap, field("metadata", "[]"), field("metadata", "null")), INVALID_RETAINED_ENTRY);
        rejects(SessionId.of("other"), utf8(gap), CAP, SESSION_MISMATCH);
        String structured = replace(raw("tool-structured-only"),
                field("structuredJson", quote("  {\"n\":1e400,\"z\":-0}  ")), field("structuredJson", quote(" \t")));
        rejects(structured, CONTENT_REPRESENTATION_UNAVAILABLE);
        rejects(replace(structured, field("disposition", quote("CONTINUE")), field("disposition", quote("INVALID"))),
                INVALID_RETAINED_ENTRY);
        String laterBadMetadata = replace(gap, field("metadata", "[]") + "}", field("metadata", "null") + "}");
        rejects(laterBadMetadata, INVALID_RETAINED_ENTRY);
        rejects(SessionId.of("other"), utf8(laterBadMetadata), CAP, INVALID_RETAINED_ENTRY);
    }

    @Test
    void strictEncodingFixturesRejectRawBytesWhilePreservingEscapedNul() {
        String directory = "strict-encoding-revision-02/";
        List<String[]> rows = new String(resource(directory + "manifest.tsv"), StandardCharsets.US_ASCII)
            .lines()
            .skip(1)
            .map(line -> line.split("\t"))
            .toList();
        assertEquals(9, rows.size());
        assertEquals(Set.of("utf16-be-with-bom.bin", "utf16-le-with-bom.bin", "utf32-be-without-bom.bin",
                        "utf32-le-without-bom.bin", "utf32-be-with-bom.bin", "utf32-le-with-bom.bin",
                        "raw-nul-in-string.bin", "raw-nul-in-structure.bin", "escaped-nul.json"),
                rows
                    .stream()
                    .map(row -> row[0])
                    .collect(Collectors.toSet()));
        assertAll("Independent strict UTF8 encoding vectors",
                rows
                    .stream()
                    .map(row -> (Executable) () -> {
                        byte[] bytes = resource(directory + row[0]);
                        assertEquals(Integer.parseInt(row[1]), bytes.length, row[0]);
                        assertEquals(row[2],
                                HexFormat.of().formatHex(MessageDigest
                                    .getInstance("SHA-256")
                                    .digest(bytes)), row[0]);
                        if (row[0].equals("escaped-nul.json")) {
                            assertEquals("VALID_EXACT_NUL", row[3]);
                            assertEquals(textEntryValue(units(0)), SessionEntryCodec.decode(SESSION, bytes, CAP));
                        } else {
                            assertEquals("INVALID_RETAINED_ENTRY", row[3]);
                            rejects(SESSION, bytes, CAP, INVALID_RETAINED_ENTRY);
                        }
                    }));
    }
}
