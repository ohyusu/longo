package io.github.ohyusu.longo.api.wire;

import java.util.Collections;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Independent frozen Python/RFC bytes; no expected output is computed by the Java writer.
 */
class PublicContentCodecContractTest {
    private static final Properties GOLDEN = loadGolden();
    private static final String RAW_STRUCTURED =
            " \n{\"n\":9007199254740993.01,\"exp\":1e400,\"neg\":-0,\"s\":\"\\u0061\"}\r\n ";

    @ParameterizedTest(name = "{0}")
    @MethodSource("goldenCases")
    void actualCarriersMatchIndependentlyFrozenBytesAndDigest(String id, Supplier<CanonicalMaterial> encode) {
        CanonicalMaterial actual = encode.get();
        byte[] expected = Base64.getDecoder().decode(GOLDEN.getProperty(id + ".bytes"));
        assertThat(actual.bytes()).as(id + " canonical UTF-8 bytes").isEqualTo(expected);
        assertThat(actual.digest()).as(id + " SHA-256").isEqualTo(GOLDEN.getProperty(id + ".digest"));
        assertThat(actual.byteLength()).isEqualTo(Integer.parseInt(GOLDEN.getProperty(id + ".byteLength")));
    }

    static Stream<Arguments> goldenCases() {
        List<Arguments> cases = new ArrayList<>();
        cases.add(message("message-empty-text", List.of(MessageContent.text(""))));
        cases.add(message("message-unicode-controls", List.of(MessageContent.text(controls()))));
        cases.add(
                message("message-block-boundaries",
                        List.of(MessageContent.text("a"), MessageContent.text("b"), MessageContent.text(""))));
        cases.add(message("message-fused-text", List.of(MessageContent.text("ab"))));
        cases.add(
                message("message-reversed-blocks",
                        List.of(MessageContent.text("b"), MessageContent.text("a"), MessageContent.text(""))));
        cases.add(
                message("message-embedded",
                        List.of(MessageContent.resource(ResourceDescriptor.embedded("application/octet-stream",
                                new byte[] {0, 1, 2, (byte) 253, (byte) 254, (byte) 255}, Optional.of("  report.bin  "))))));
        cases.add(
                message("message-empty-embedded",
                        List.of(MessageContent.resource(ResourceDescriptor.embedded("application/octet-stream",
                                new byte[0])))));
        cases.add(
                message("message-reference-complete",
                        List.of(MessageContent.resource(
                                new ResourceDescriptor.Reference(URI.create("https://EXAMPLE.test/%7e?x=%2f"),
                                        "application/pdf", Optional.of(Instant.parse("2026-10-23T01:02:03.123456Z")),
                                        Optional.of(" reference "))))));
        cases.add(
                message("message-reference-upper",
                        List.of(MessageContent.resource(reference("https://EXAMPLE.test/%7e?x=%2f")))));
        cases.add(
                message("message-reference-lower",
                        List.of(MessageContent.resource(reference("https://example.test/%7E?x=%2F")))));
        cases.add(
                message("message-provider-spaces",
                        List.of(MessageContent.resource(
                                new ResourceDescriptor.ProviderOwned(" provider ", " resource ", "application/pdf",
                                        Optional.of(" name "))))));
        cases.add(
                message("message-provider-whitespace",
                        List.of(MessageContent.resource(
                                new ResourceDescriptor.ProviderOwned(" \t", "\n ", "application/pdf", Optional.empty())))));
        cases.add(
                tool("tool-combined-structured",
                        ToolResultPayload.of(List.of(new ToolResultPayload.Text(" result "),
                                        new ToolResultPayload.Resource(ResourceDescriptor.embedded("application/octet"
                                                + "-stream", new byte[] {1}, Optional.of(" binary ")))),
                                Optional.of(RAW_STRUCTURED))));
        cases.add(tool("tool-structured-only", ToolResultPayload.of(List.of(), Optional.of("\n null \t"))));
        cases.add(tool("tool-structured-integer", ToolResultPayload.structured("", "{\"n\":1}")));
        cases.add(tool("tool-structured-decimal", ToolResultPayload.structured("", "{\"n\":1.0}")));
        cases.add(tool("tool-structured-literal", ToolResultPayload.structured("", "{\"s\":\"a\"}")));
        cases.add(tool("tool-structured-escaped", ToolResultPayload.structured("", "{\"s\":\"\\u0061\"}")));
        cases.add(
                tool("tool-reference",
                        ToolResultPayload.of(List.of(new ToolResultPayload.Text("x"),
                                        new ToolResultPayload.Resource(reference("https://example.test/a"))),
                                Optional.empty())));
        cases.add(message("message-nfc", List.of(MessageContent.text("\u00e9"))));
        cases.add(message("message-nfd", List.of(MessageContent.text("e\u0301"))));
        return cases.stream();
    }

    @Test
    void completeEscapedUtf8MaterialMayReachExactlySixteenMiB() {
        String text = exactLimitText();
        CanonicalMaterial actual = PublicContentCodec.messagePayload(List.of(MessageContent.text(text)));
        assertThat(actual.byteLength()).isEqualTo(16 * 1024 * 1024);
        assertThat(actual.digest()).isEqualTo(GOLDEN.getProperty("limit.digest"));
        assertThat(actual.bytes()).startsWith("{\"content\":[{\"text\":\"\\u0000".getBytes(StandardCharsets.UTF_8));
        assertThat(text.length()).isLessThan(4_194_304);
    }

    @Test
    void oneMoreEncodedByteFailsInsteadOfReturningPartialMaterial() {
        MessageContent.Text text = MessageContent.text(exactLimitText() + "x");
        assertThatThrownBy(() -> PublicContentCodec.messagePayload(List.of(text))).isInstanceOf(
                IllegalArgumentException.class);
    }

    @Test
    void embeddedCarrierLimitDoesNotIgnoreBase64AndJsonOverhead() {
        ResourceDescriptor.Embedded resource =
                ResourceDescriptor.embedded("application/octet-stream", new byte[16 * 1024 * 1024]);
        assertThatThrownBy(() -> PublicContentCodec.messagePayload(List.of(MessageContent.resource(resource))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void materialAndResourcesRemainDefensiveAcrossCallerMutation() {
        byte[] input = {0, 1, 2, (byte) 253, (byte) 254, (byte) 255};
        ResourceDescriptor.Embedded resource =
                ResourceDescriptor.embedded("application/octet-stream", input, Optional.of("  report.bin  "));
        input[0] = 99;
        byte[] outward = resource.data();
        outward[1] = 99;
        List<MessageContent> content = new ArrayList<>(List.of(MessageContent.resource(resource)));
        CanonicalMaterial material = PublicContentCodec.messagePayload(content);
        content.clear();
        byte[] bytes = material.bytes();
        bytes[0] = 0;
        assertThat(material.bytes()).isEqualTo(Base64
            .getDecoder()
            .decode(GOLDEN.getProperty("message-embedded.bytes")));
        assertThat(material.digest()).isEqualTo(GOLDEN.getProperty("message-embedded.digest"));
        assertThat(material.toString()).doesNotContain("report.bin", "dataBase64");
    }

    @Test
    void lexicalUriDifferencesSurviveJavaUriEquality() {
        ResourceDescriptor.Reference upper = reference("https://EXAMPLE.test/%7e?x=%2f");
        ResourceDescriptor.Reference lower = reference("https://example.test/%7E?x=%2F");
        assertThat(upper.uri()).isEqualTo(lower.uri());
        assertThat(PublicContentCodec.messagePayload(List.of(MessageContent.resource(upper))).digest())
            .isNotEqualTo(PublicContentCodec.messagePayload(List.of(MessageContent.resource(lower))).digest());
    }

    @Test
    void wrongPartCountAndEmptyMessageAreRejectedAtTheTypedBoundary() {
        assertThatThrownBy(() -> PublicContentCodec.messagePayload(List.of())).isInstanceOf(
                IllegalArgumentException.class);
        assertThatThrownBy(() -> PublicContentCodec.messagePayload(Collections.nCopies(257,
                MessageContent.text(""))))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(PublicContentCodec
            .messagePayload(Collections.nCopies(256, MessageContent.text("")))
            .byteLength())
            .isPositive();
    }

    @Test
    void oversizedListIsRejectedBeforeCopyingOrReadingAnyElement() {
        List<MessageContent> oversized = new AbstractList<>() {
            @Override
            public int size() {
                return Integer.MAX_VALUE;
            }

            @Override
            public MessageContent get(int index) {
                throw new AssertionError("Oversized content must be rejected before reading an element");
            }

            @Override
            public Object[] toArray() {
                throw new AssertionError("Oversized content must be rejected before allocating an array");
            }

            @Override
            public <T> T[] toArray(T[] target) {
                throw new AssertionError("Oversized content must be rejected before copying");
            }
        };
        assertThatThrownBy(() -> PublicContentCodec.messagePayload(oversized)).isInstanceOf(
                IllegalArgumentException.class);
    }

    @Test
    void repeatedLargeTextCannotProduceAnOversizedMaterial() {
        MessageContent.Text shared = MessageContent.text("x".repeat(4_194_304));
        // A small list reuses one immutable carrier. This is a budget witness, not a timing benchmark.
        assertThatThrownBy(() -> PublicContentCodec.messagePayload(Collections.nCopies(256, shared)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void expiryWithNanosecondsIsRejectedInsteadOfSilentlyTruncated() {
        ResourceDescriptor.Reference reference = new ResourceDescriptor.Reference(URI.create("https://example.test/a"),
                "application/pdf", Optional.of(Instant.parse("2026-10-23T01:02:03.123456001Z")), Optional.empty());
        assertThatThrownBy(() -> PublicContentCodec.messagePayload(List.of(MessageContent.resource(reference))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @MethodSource("malformedText")
    void internalMalformedUtf16CarrierDoesNotBecomeWireMaterial(String malformed) {
        MessageContent.Text internal = MessageContent.text(malformed);
        assertThat(internal.value()).isEqualTo(malformed);
        assertThatThrownBy(() -> PublicContentCodec.messagePayload(List.of(internal)))
            .isInstanceOf(IllegalArgumentException.class);
        ToolResultPayload tool = ToolResultPayload.structured("", "{\"x\":\"" + malformed + "\"}");
        assertThatThrownBy(() -> PublicContentCodec.toolResultPayload(tool)).isInstanceOf(
                IllegalArgumentException.class);
    }

    static Stream<String> malformedText() {
        return Stream.of(String.valueOf((char) 0xD800), String.valueOf((char) 0xDC00),
                new String(new char[] {(char) 0xDC00, (char) 0xD800}),
                new String(new char[] {(char) 0xD800, (char) 0xD801}));
    }

    private static String exactLimitText() {
        return String.valueOf((char) 0).repeat(Integer.parseInt(GOLDEN.getProperty("limit.nulCount")))
                + "x".repeat(Integer.parseInt(GOLDEN.getProperty("limit.asciiCount")));
    }

    private static String controls() {
        StringBuilder result = new StringBuilder();
        for (int value = 0; value < 32; value++) {
            result.append((char) value);
        }
        return result + "\"\\/\u2028\u2029\u00e9 e\u0301 😀 " + Character.toString(0x10FFFF);
    }

    private static ResourceDescriptor.Reference reference(String uri) {
        return new ResourceDescriptor.Reference(URI.create(uri), "application/pdf", Optional.empty(), Optional.empty());
    }

    private static Arguments message(String id, List<MessageContent> content) {
        return Arguments.of(id, (Supplier<CanonicalMaterial>) () -> PublicContentCodec.messagePayload(content));
    }

    private static Arguments tool(String id, ToolResultPayload payload) {
        return Arguments.of(id, (Supplier<CanonicalMaterial>) () -> PublicContentCodec.toolResultPayload(payload));
    }

    private static Properties loadGolden() {
        Properties properties = new Properties();
        try (InputStream input =
                PublicContentCodecContractTest.class.getResourceAsStream("/s1a-oracle/golden.properties")) {
            if (input == null) {
                throw new IllegalStateException("Frozen independent oracle is missing");
            }
            properties.load(input);
            return properties;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to read frozen oracle", failure);
        }
    }
}
