package io.github.ohyusu.longo.protocol.decode;

import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import static org.junit.jupiter.api.Assertions.*;

class ContentMaterialsContractTest {
    private static final String MESSAGE_SCHEMA = "compileflow-agent.message-payload/v1";
    private static final String TOOL_SCHEMA = "compileflow-agent.tool-result-payload/v1";
    private static final int CAP = 16 * 1024 * 1024;
    private static final Properties GOLDEN = golden();

    @Test
    void adoptsAndReadsMessagesAgainstExistingIndependentLiteralBytesAndDigests() {
        messageGolden("message-empty-text", List.of(MessageContent.text("")));
        messageGolden("message-block-boundaries",
                List.of(MessageContent.text("a"), MessageContent.text("b"), MessageContent.text("")));
        messageGolden("message-fused-text", List.of(MessageContent.text("ab")));
        messageGolden("message-reversed-blocks",
                List.of(MessageContent.text("b"), MessageContent.text("a"), MessageContent.text("")));
        messageGolden("message-embedded",
                List.of(MessageContent.resource(ResourceDescriptor.embedded("application/octet-stream",
                        new byte[] {0, 1, 2, (byte) 253, (byte) 254, (byte) 255}, Optional.of("  report.bin  ")))));
        messageGolden("message-empty-embedded",
                List.of(MessageContent.resource(ResourceDescriptor.embedded("application/octet-stream", new byte[0]))));
        messageGolden("message-reference-complete",
                List.of(MessageContent.resource(
                        new ResourceDescriptor.Reference(URI.create("https://EXAMPLE.test/%7e?x=%2f"), "application/pdf",
                                Optional.of(Instant.parse("2026-10-23T01:02:03.123456Z")), Optional.of(" reference ")))));
        messageGolden("message-reference-upper",
                List.of(MessageContent.resource(reference("https://EXAMPLE.test/%7e?x=%2f"))));
        messageGolden("message-reference-lower",
                List.of(MessageContent.resource(reference("https://example.test/%7E?x=%2F"))));
        messageGolden("message-provider-spaces",
                List.of(MessageContent.resource(
                        new ResourceDescriptor.ProviderOwned(" provider ", " resource ", "application/pdf",
                                Optional.of(" name ")))));
        messageGolden("message-provider-whitespace",
                List.of(MessageContent.resource(
                        new ResourceDescriptor.ProviderOwned(" \t", "\n ", "application/pdf", Optional.empty()))));
        messageGolden("message-nfc", List.of(MessageContent.text("\u00E9")));
        messageGolden("message-nfd", List.of(MessageContent.text("e\u0301")));
    }

    @Test
    void adoptsAndReadsToolsWithoutRewritingInnerLexemesOrOptionalFields() {
        String raw = " \n{\"n\":9007199254740993.01,\"exp\":1e400,\"neg\":-0,\"s\":\"" + escaped("0061") + "\"}\r\n ";
        toolGolden("tool-combined-structured",
                ToolResultPayload.of(List.of(new ToolResultPayload.Text(" result "),
                                new ToolResultPayload.Resource(ResourceDescriptor.embedded("application/octet-stream",
                                        new byte[] {1}, Optional.of(" binary ")))), Optional.of(raw)));
        toolGolden("tool-structured-only", ToolResultPayload.of(List.of(), Optional.of("\n null \t")));
        toolGolden("tool-structured-integer", ToolResultPayload.structured("", "{\"n\":1}"));
        toolGolden("tool-structured-decimal", ToolResultPayload.structured("", "{\"n\":1.0}"));
        toolGolden("tool-structured-literal", ToolResultPayload.structured("", "{\"s\":\"a\"}"));
        toolGolden("tool-structured-escaped", ToolResultPayload.structured("", "{\"s\":\"" + escaped("0061") + "\"}"));
        toolGolden("tool-reference",
                ToolResultPayload.of(List.of(new ToolResultPayload.Text("x"),
                                new ToolResultPayload.Resource(reference("https://example.test/a"))), Optional.empty()));
    }

    @Test
    void bindsExactOriginalBytesLengthDigestAndCanonicalSpelling() {
        byte[] canonical = bytes("message-empty-text");
        String digest = GOLDEN.getProperty("message-empty-text.digest");
        failure(MaterialReadException.Reason.LENGTH_MISMATCH, () -> ContentMaterials.readMessagePayload(canonical,
                digest, canonical.length - 1));
        failure(MaterialReadException.Reason.LENGTH_MISMATCH, () -> ContentMaterials.readMessagePayload(canonical,
                digest, -1));
        for (String wrong : List.of("sha256:" + "0".repeat(64), digest.toUpperCase(), digest.substring(7), "sha256:123")) {
            failure(MaterialReadException.Reason.DIGEST_MISMATCH, () -> ContentMaterials.readMessagePayload(canonical,
                    wrong, canonical.length));
        }
        byte[] changed = canonical.clone();
        changed[changed.length - 2] = 'x';
        failure(MaterialReadException.Reason.DIGEST_MISMATCH, () -> ContentMaterials.readMessagePayload(changed, digest,
                changed.length));
        for (String noncanonical :
                List.of(" " + new String(canonical, StandardCharsets.UTF_8),
                        new String(canonical, StandardCharsets.UTF_8) + "\n",
                        "{\"schema\":\"" + MESSAGE_SCHEMA + "\",\"content\":[{\"type\":\"text\",\"text\":\"\"}]}")) {
            failure(MaterialReadException.Reason.NON_CANONICAL, () -> readMessage(noncanonical));
        }
        String outerEscaped = "{\"content\":[{\"text\":\"" + escaped("0061") + "\",\"type\":\"text\"}],\"schema\":\""
                + MESSAGE_SCHEMA + "\"}";
        failure(MaterialReadException.Reason.NON_CANONICAL, () -> readMessage(outerEscaped));
        String tool = new String(bytes("tool-structured-only"), StandardCharsets.UTF_8);
        failure(MaterialReadException.Reason.NON_CANONICAL, () -> readTool(tool + "\n"));
        failure(MaterialReadException.Reason.LENGTH_MISMATCH, () -> ContentMaterials.readToolResultPayload(bytes(
                        "tool-structured-only"), GOLDEN.getProperty("tool-structured-only.digest"), 1));
        failure(MaterialReadException.Reason.DIGEST_MISMATCH, () -> ContentMaterials.readToolResultPayload(bytes(
                        "tool-structured-only"), "sha256:" + "0".repeat(64), bytes("tool-structured-only").length));
    }

    @Test
    void distinguishesEmptyTextAbsentStructuredValueAndInvalidOuterShapes() {
        String textOnly = "{\"parts\":[{\"text\":\"\",\"type\":\"text\"}],\"schema\":\"" + TOOL_SCHEMA + "\"}";
        assertEquals(ToolResultPayload.text(""), readTool(textOnly).payload());
        assertTrue(readTool(textOnly).payload().structuredJson().isEmpty());
        for (String bad :
                List.of("{\"content\":[],\"schema\":\"" + MESSAGE_SCHEMA + "\"}",
                        "{\"content\":[{\"text\":null,\"type\":\"text\"}],\"schema\":\"" + MESSAGE_SCHEMA + "\"}",
                        "{\"content\":[{\"text\":\"\",\"type\":\"text\",\"extra\":true}],\"schema\":\"" + MESSAGE_SCHEMA + "\"}")) {
            failure(MaterialReadException.Reason.INVALID_MATERIAL, () -> readMessage(bad));
        }
        failure(MaterialReadException.Reason.UNSUPPORTED_SCHEMA, () -> readMessage(new String(bytes(
                        "message-empty-text"), StandardCharsets.UTF_8)
            .replace("/v1", "/v999")));
        failure(MaterialReadException.Reason.UNSUPPORTED_SCHEMA, () -> readTool(new String(bytes("tool-structured-only"),
                StandardCharsets.UTF_8)
            .replace("/v1", "/v999")));
        failure(MaterialReadException.Reason.INVALID_MATERIAL, () -> readTool(
                "{\"parts\":[],\"schema\":\"" + TOOL_SCHEMA + "\"}"));
        failure(MaterialReadException.Reason.INVALID_MATERIAL, () -> readTool(
                "{\"parts\":[],\"schema\":\"" + TOOL_SCHEMA + "\",\"structuredJson\":null}"));
        for (String inner : List.of("", " ", "\t\r\n")) {
            failure(MaterialReadException.Reason.INVALID_STRUCTURED_JSON, () -> readTool(toolJson(inner)));
        }
    }

    @Test
    void innerJsonAcceptsAnyRootLongNumbersLongNamesAndExactly64ContainersWithoutReencoding() {
        for (String inner :
                List.of("null", "true", "false", "-0", "1e400", "9".repeat(4096),
                        "{\"" + "k".repeat(70_000) + "\":1e400}", "[true,null,1e400]", "\"a\"",
                        "[".repeat(64) + "0" + "]".repeat(64), " \r\n{\"n\":1.000,\"s\":\"" + escaped("0061") + "\"}\t ")) {
            ToolResultPayload payload = ToolResultPayload.structured("", inner);
            assertEquals(payload, ContentMaterials.adoptToolResultPayload(payload).payload());
            var material = readTool(toolJson(inner));
            assertEquals(Optional.of(inner), material.payload().structuredJson());
            assertArrayEquals(toolJson(inner).getBytes(StandardCharsets.UTF_8), material.canonicalMaterial().bytes());
        }
    }

    @Test
    void innerJsonRejectsDecodedDuplicatesInvalidEscapesAndExcessDepthAtBothEntrypoints() {
        for (String inner :
                List.of("{\"a\":1,\"a\":2}", "{\"a\":1,\"" + escaped("0061") + "\":2}", "\"" + escaped("D800") + "\"",
                        "{\"" + escaped("DC00") + "\":1}", "null true", "[1,]", "01", "NaN",
                        "[".repeat(65) + "0" + "]".repeat(65))) {
            failure(MaterialReadException.Reason.INVALID_STRUCTURED_JSON, () -> ContentMaterials.adoptToolResultPayload(ToolResultPayload.structured(
                    "", inner)));
            failure(MaterialReadException.Reason.INVALID_STRUCTURED_JSON, () -> readTool(toolJson(inner)));
        }
    }

    @Test
    void resourcesKeepAllBranchesAndRejectProviderAuthorityInToolMaterial() {
        String owned =
                "{\"mediaType\":\"application/pdf\",\"providerId\":\"provider\","
                + "\"resourceId\":\"r\",\"type\":\"providerOwned\"}";
        String badPadding =
                "{\"dataBase64\":\"AB==\",\"mediaType\":\"application/pdf\"," + "\"type\":\"embedded\"}";
        failure(MaterialReadException.Reason.INVALID_MATERIAL, () -> readTool(
                "{\"parts\":[{\"descriptor\":" + owned + ",\"type\":\"resource\"}],\"schema\":\"" + TOOL_SCHEMA + "\"}"));
        for (String descriptor :
                List.of(badPadding,
                        "{\"mediaType\":\"application/pdf\",\"type\":\"reference\",\"uri\":\"relative/path\"}",
                        "{\"mediaType\":\"application/pdf\",\"type\":\"providerOwned\",\"resourceId\":\"r\"}")) {
            failure(MaterialReadException.Reason.INVALID_MATERIAL, () -> readMessage(resourceJson(descriptor)));
        }
        // Unresolvable URI schemes remain lexical descriptors, not a request to open a URL or file.
        String uri = "unregistered-test-scheme:opaque%2Fidentity";
        var content = List.<MessageContent>of(MessageContent.resource(reference(uri)));
        var adopted = ContentMaterials.adoptMessagePayload(content);
        var recovered = ContentMaterials.readMessagePayload(adopted.canonicalMaterial().bytes(),
                adopted.canonicalMaterial().digest(), adopted.canonicalMaterial().byteLength());
        assertEquals(content, recovered.content());
    }

    @Test
    void legalWireBeyondCurrentCarrierIsNotMisclassifiedAsInvalidMaterial() {
        String name = Character.toString(0x1F600).repeat(513);
        for (String descriptor :
                List.of("{\"dataBase64\":\"\",\"mediaType\":\"text/plain\",\"name\":" + quote(name)
                        + ",\"type\":\"embedded\"}",
                        "{\"mediaType\":\"text/plain\",\"name\":" + quote(name)
                        + ",\"type\":\"reference\",\"uri\":\"https://example.invalid/a\"}",
                        "{\"mediaType\":\"text/plain\",\"name\":" + quote(name)
                        + ",\"providerId\":\"p\",\"resourceId\":\"r\",\"type\":\"providerOwned\"}")) {
            failure(MaterialReadException.Reason.CONTENT_REPRESENTATION_UNAVAILABLE, () -> readMessage(
                    resourceJson(descriptor)));
            String extraBadPart =
                    resourceJson(descriptor)
                .replace("}],\"schema\"", "},{\"text\":null,\"type\":\"text\"}],\"schema\"");
            failure(MaterialReadException.Reason.INVALID_MATERIAL, () -> readMessage(extraBadPart));
        }
    }

    @Test
    void usesExact16MiBOuterCapAndDefensiveOwnedSnapshots() {
        int nulCount = Integer.parseInt(GOLDEN.getProperty("limit.nulCount"));
        int asciiCount = Integer.parseInt(GOLDEN.getProperty("limit.asciiCount"));
        String value = Character.toString(0).repeat(nulCount) + "x".repeat(asciiCount);
        String literal = "{\"content\":[{\"text\":\"" + escaped("0000").repeat(nulCount) + "x".repeat(asciiCount)
                + "\",\"type\":\"text\"}],\"schema\":\"" + MESSAGE_SCHEMA + "\"}";
        byte[] expected = literal.getBytes(StandardCharsets.UTF_8);
        assertEquals(CAP, expected.length);
        assertEquals(GOLDEN.getProperty("limit.digest"), digest(expected));
        var adopted = ContentMaterials.adoptMessagePayload(List.of(MessageContent.text(value)));
        assertArrayEquals(expected, adopted.canonicalMaterial().bytes());
        var read = ContentMaterials.readMessagePayload(expected, GOLDEN.getProperty("limit.digest"), CAP);
        assertEquals(List.of(MessageContent.text(value)), read.content());
        failure(MaterialReadException.Reason.ENCODING_FAILED, () -> ContentMaterials.adoptMessagePayload(List.of(MessageContent.text(
                value + "x"))));
        byte[] oversized = new byte[CAP + 1];
        failure(MaterialReadException.Reason.BYTE_LIMIT, () -> ContentMaterials.readMessagePayload(oversized,
                digest(oversized), oversized.length));
        failure(MaterialReadException.Reason.BYTE_LIMIT, () -> ContentMaterials.readToolResultPayload(oversized,
                digest(oversized), oversized.length));
        List<MessageContent> input = new ArrayList<>(List.of(MessageContent.text("")));
        var snapshot = ContentMaterials.adoptMessagePayload(input);
        input.clear();
        assertEquals(List.of(MessageContent.text("")), snapshot.content());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.content().clear());
        byte[] raw = bytes("message-empty-text");
        var retained =
                ContentMaterials.readMessagePayload(raw, GOLDEN.getProperty("message-empty-text.digest"), raw.length);
        Arrays.fill(raw, (byte) 0);
        byte[] returned = retained.canonicalMaterial().bytes();
        Arrays.fill(returned, (byte) 0);
        assertArrayEquals(bytes("message-empty-text"), retained.canonicalMaterial().bytes());
    }

    private static void messageGolden(String id, List<MessageContent> content) {
        checkGolden(id, ContentMaterials.adoptMessagePayload(content).canonicalMaterial());
        byte[] bytes = bytes(id);
        var decoded = ContentMaterials.readMessagePayload(bytes, GOLDEN.getProperty(id + ".digest"), bytes.length);
        assertEquals(content, decoded.content(), id);
        checkGolden(id, decoded.canonicalMaterial());
    }

    private static void toolGolden(String id, ToolResultPayload payload) {
        checkGolden(id, ContentMaterials.adoptToolResultPayload(payload).canonicalMaterial());
        byte[] bytes = bytes(id);
        var decoded = ContentMaterials.readToolResultPayload(bytes, GOLDEN.getProperty(id + ".digest"), bytes.length);
        assertEquals(payload, decoded.payload(), id);
        checkGolden(id, decoded.canonicalMaterial());
    }

    private static void checkGolden(String id, CanonicalMaterial actual) {
        assertArrayEquals(bytes(id), actual.bytes(), id);
        assertEquals(GOLDEN.getProperty(id + ".digest"), actual.digest(), id);
        assertEquals(Integer.parseInt(GOLDEN.getProperty(id + ".byteLength")), actual.byteLength(), id);
    }

    private static ContentMaterials.MessageMaterial readMessage(String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        return ContentMaterials.readMessagePayload(bytes, digest(bytes), bytes.length);
    }

    private static ContentMaterials.ToolMaterial readTool(String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        return ContentMaterials.readToolResultPayload(bytes, digest(bytes), bytes.length);
    }

    private static String toolJson(String inner) {
        return "{\"parts\":[{\"text\":\"\",\"type\":\"text\"}],\"schema\":\"" + TOOL_SCHEMA + "\",\"structuredJson\":"
                + quote(inner) + "}";
    }

    private static String resourceJson(String descriptor) {
        return "{\"content\":[{\"descriptor\":" + descriptor + ",\"type\":\"resource\"}],\"schema\":\"" + MESSAGE_SCHEMA
                + "\"}";
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\f' -> out.append("\\f");
                case '\r' -> out.append("\\r");
                default -> {
                    if (c < 32) {
                        out.append(escaped(String.format("%04x", (int) c)));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static ResourceDescriptor.Reference reference(String uri) {
        return new ResourceDescriptor.Reference(URI.create(uri), "application/pdf", Optional.empty(), Optional.empty());
    }

    private static byte[] bytes(String id) {
        return Base64.getDecoder().decode(GOLDEN.getProperty(id + ".bytes"));
    }

    private static String escaped(String digits) {
        return Character.toString(92) + "u" + digits;
    }

    private static String digest(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void failure(MaterialReadException.Reason reason, Executable action) {
        var failure = assertThrows(MaterialReadException.class, action);
        assertEquals(reason, failure.reason());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private static Properties golden() {
        Properties values = new Properties();
        try (InputStream input =
                ContentMaterialsContractTest.class.getResourceAsStream("/content-material/golden.properties")) {
            if (input == null) {
                throw new AssertionError("Existing independent literal oracle missing");
            }
            values.load(input);
            return values;
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }
}
