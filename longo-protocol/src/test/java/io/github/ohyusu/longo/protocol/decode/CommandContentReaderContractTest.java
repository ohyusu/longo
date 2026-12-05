package io.github.ohyusu.longo.protocol.decode;

import org.junit.jupiter.api.function.Executable;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class CommandContentReaderContractTest {
    @Test
    void rawBodyAndCanonicalIntentHaveIndependentExactByteCaps() {
        String atCap = "{}" + " ".repeat(CommandReaderFixtures.CAP - 2);
        var body = CommandReaderFixtures.raw(CommandReaderFixtures.utf8(atCap));
        assertEquals(CommandReaderFixtures.CAP, body.byteLength());
        var reader = SelectedCommandReader.forVersion(CommandReaderFixtures.VERSION);
        var result = reader.read(body, CommandReaderFixtures.baseContext("CANCEL_TURN"));
        assertArrayEquals(CommandReaderFixtures.bytes(CommandReaderFixtures.GOLDEN, "cancel-minimal.bytes"),
                result.canonicalIntent().bytes());
        var tooLarge = CommandReaderFixtures.raw(CommandReaderFixtures.utf8(atCap + " "));
        assertEquals(CommandReaderFixtures.CAP + 1, tooLarge.byteLength());
        assertFailure(CommandReadException.Reason.REQUEST_TOO_LARGE, () -> reader.read(tooLarge,
                CommandReaderFixtures.baseContext("CANCEL_TURN")));
        var transportFailure = assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(CommandReaderFixtures.utf8(
                        atCap + " "), CommandReaderFixtures.CAP));
        assertEquals(WireDecodeException.Reason.BYTE_LIMIT, transportFailure.reason());
    }

    @Test
    void exactOneMebibyteIntentMatchesTheFrozenLiteralRecipeAndOneMoreByteFails() {
        var limits = CommandReaderFixtures.BOUNDARY;
        int nulCount = Integer.parseInt(limits.getProperty("textExact.nulCount"));
        int asciiCount = Integer.parseInt(limits.getProperty("textExact.asciiCount"));
        String text = CommandReaderFixtures.emoji(1) + Character.toString(0).repeat(nulCount) + "x".repeat(asciiCount);
        String body = CommandReaderFixtures.textBody(text);
        assertTrue(CommandReaderFixtures.utf8(body).length < CommandReaderFixtures.CAP);
        byte[] expected = CommandReaderFixtures.join(CommandReaderFixtures.bytes(limits, "textExact.prefixBase64"),
                CommandReaderFixtures.utf8(CommandReaderFixtures.emoji(1)),
                CommandReaderFixtures.utf8((Character.toString(92) + "u0000").repeat(nulCount)),
                CommandReaderFixtures.utf8("x".repeat(asciiCount)),
                CommandReaderFixtures.bytes(limits, "textExact.suffixBase64"));
        assertEquals(CommandReaderFixtures.CAP, expected.length);
        assertEquals(limits.getProperty("textExact.digest"), CommandReaderFixtures.sha256(expected));
        var result = CommandReaderFixtures.read(body, CommandReaderFixtures.baseContext("SUBMIT"));
        assertArrayEquals(expected, result.canonicalIntent().bytes());
        assertEquals(limits.getProperty("textExact.digest"), result.canonicalIntent().digest());
        String over = CommandReaderFixtures.textBody(text + "x");
        assertTrue(CommandReaderFixtures.utf8(over).length < CommandReaderFixtures.CAP);
        assertFailure(CommandReadException.Reason.INTENT_NORMALIZATION_FAILED, () -> CommandReaderFixtures.read(over,
                CommandReaderFixtures.baseContext("SUBMIT")));
        // The same exact request gains delegation envelope overhead from trusted context.
        assertFailure(CommandReadException.Reason.INTENT_NORMALIZATION_FAILED, () -> CommandReaderFixtures.read(body,
                CommandReaderFixtures.context("submit-delegated")));
    }

    @Test
    void embeddedBase64ExpansionUsesCompleteIntentBytesRatherThanDecodedDataSize() {
        var limits = CommandReaderFixtures.BOUNDARY;
        int fit = Integer.parseInt(limits.getProperty("embeddedFits.rawZeroByteCount"));
        int over = Integer.parseInt(limits.getProperty("embeddedNextBase64Group.rawZeroByteCount"));
        String encoded = "AAAA".repeat(fit / 3);
        String descriptor = "{\"type\":\"embedded\",\"mediaType\":\"application/octet-stream\",\"dataBase64\":"
                + CommandReaderFixtures.quote(encoded) + "}";
        String body = CommandReaderFixtures.resourceBody(descriptor);
        assertTrue(CommandReaderFixtures.utf8(body).length < CommandReaderFixtures.CAP);
        var result = CommandReaderFixtures.read(body, CommandReaderFixtures.baseContext("SUBMIT"));
        byte[] expected = CommandReaderFixtures.join(CommandReaderFixtures.bytes(limits, "embeddedFits.prefixBase64"),
                CommandReaderFixtures.utf8(encoded), CommandReaderFixtures.bytes(limits, "embeddedFits.suffixBase64"));
        assertEquals(1_048_574, expected.length);
        assertArrayEquals(expected, result.canonicalIntent().bytes());
        assertEquals(limits.getProperty("embeddedFits.digest"), result.canonicalIntent().digest());
        String overflowingBody = CommandReaderFixtures.resourceBody(
                "{\"type\":\"embedded\",\"mediaType\":\"application/octet-stream\",\"dataBase64\":"
                + CommandReaderFixtures.quote("AAAA".repeat(over / 3)) + "}");
        assertTrue(CommandReaderFixtures.utf8(overflowingBody).length < CommandReaderFixtures.CAP);
        assertFailure(CommandReadException.Reason.INTENT_NORMALIZATION_FAILED, () -> CommandReaderFixtures.read(overflowingBody,
                CommandReaderFixtures.baseContext("SUBMIT")));
    }

    @Test
    void readerDoesNotApplyTheCurrentProfilesSmallerUserInputQuota() {
        String text = "x".repeat(300_000);
        var result = CommandReaderFixtures.read(CommandReaderFixtures.textBody(text),
                CommandReaderFixtures.baseContext("SUBMIT"));
        assertTrue(result.canonicalIntent().byteLength() > 262_144);
        assertTrue(result.canonicalIntent().byteLength() < CommandReaderFixtures.CAP);
        assertEquals(text,
                assertInstanceOf(MessageContent.Text.class, submit(result).request().input().content().get(0)).value());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("currentCarrierPositiveEdges")
    void supplementaryIdentityLimitsUseScalarsWithoutUnnecessaryRejection(String field, int count) {
        String name = field.equals("name") ? CommandReaderFixtures.emoji(count) : "name";
        String provider = field.equals("providerId") ? CommandReaderFixtures.emoji(count) : "provider";
        String resource = field.equals("resourceId") ? CommandReaderFixtures.emoji(count) : "resource";
        var value = assertInstanceOf(ResourceDescriptor.ProviderOwned.class,
                descriptor(CommandReaderFixtures.read(CommandReaderFixtures.providerBody(name, provider, resource),
                        CommandReaderFixtures.baseContext("SUBMIT"))));
        assertEquals(name, value.name().orElseThrow());
        assertEquals(provider, value.providerId());
        assertEquals(resource, value.resourceId());
    }

    static Stream<Arguments> currentCarrierPositiveEdges() {
        return Stream.of(Arguments.of("name", 512), Arguments.of("providerId", 128), Arguments.of("resourceId", 512));
    }

    @ParameterizedTest(name = "{0} / {1}")
    @MethodSource("resourceNameGaps")
    void everyResourceVariantReportsLegalButUnrepresentableNamesSeparately(String type, String id, String name) {
        String common = "\"type\":" + CommandReaderFixtures.quote(type) + ",\"mediaType\":\"text/plain\",\"name\":"
                + CommandReaderFixtures.quote(name);
        String extra = switch (type) {
            case "embedded" -> ",\"dataBase64\":\"\"";
            case "reference" -> ",\"uri\":\"https://example.invalid/object\"";
            case "providerOwned" -> ",\"providerId\":\"p\",\"resourceId\":\"r\"";
            default -> throw new AssertionError();
        };
        String body = CommandReaderFixtures.resourceBody("{" + common + extra + "}");
        assertTrue(CommandReaderFixtures.utf8(body).length < CommandReaderFixtures.CAP);
        assertFailure(CommandReadException.Reason.CONTENT_REPRESENTATION_UNAVAILABLE, () -> CommandReaderFixtures.read(body,
                CommandReaderFixtures.baseContext("SUBMIT")));
    }

    static Stream<Arguments> resourceNameGaps() {
        return Stream
            .of("embedded", "reference", "providerOwned")
            .flatMap(type -> Stream.of(Arguments.of(type, "wide", CommandReaderFixtures.emoji(513)),
                    Arguments.of(type, "nul", Character.toString(0))));
    }

    @ParameterizedTest
    @ValueSource(ints = {0x0085, 0x180E, 0x200B})
    void nonblankDisplayNamesOutsideTheFixedWhitespaceSetAreAccepted(int codePoint) {
        String name = Character.toString(codePoint);
        var value = descriptor(CommandReaderFixtures.read(CommandReaderFixtures.providerBody(name, " ", "  "),
                CommandReaderFixtures.baseContext("SUBMIT")));
        assertEquals(name, value.name().orElseThrow());
        var provider = assertInstanceOf(ResourceDescriptor.ProviderOwned.class, value);
        assertEquals(" ", provider.providerId());
        assertEquals("  ", provider.resourceId());
    }

    @Test
    void namesAndProviderIdentityKeepWhitespaceAndControlsExactly() {
        String name = " " + Character.toString(0) + "x " + Character.toString(0);
        String provider = Character.toString(0) + " provider ";
        String resource = " resource " + Character.toString(0);
        var value = assertInstanceOf(ResourceDescriptor.ProviderOwned.class,
                descriptor(CommandReaderFixtures.read(CommandReaderFixtures.providerBody(name, provider, resource),
                        CommandReaderFixtures.baseContext("SUBMIT"))));
        assertEquals(name, value.name().orElseThrow());
        assertEquals(provider, value.providerId());
        assertEquals(resource, value.resourceId());
    }

    @Test
    void metadataScalarEdgesAndEncounterOrderDoNotUseLegacyApiMetadataRules() {
        String supplementaryKey = CommandReaderFixtures.emoji(64);
        String supplementaryValue = CommandReaderFixtures.emoji(4096);
        String nulKey = Character.toString(0);
        String body = "{\"input\":{\"content\":[{\"type\":\"text\",\"text\":\"\"}],\"metadata\":{"
                + CommandReaderFixtures.quote("  ") + ":\"\"," + CommandReaderFixtures.quote(supplementaryKey) + ":"
                + CommandReaderFixtures.quote(supplementaryValue) + "," + CommandReaderFixtures.quote(nulKey)
                + ":\"last\"}}}";
        var metadata = submit(CommandReaderFixtures.read(body, CommandReaderFixtures.baseContext("SUBMIT")))
            .request()
            .input()
            .metadata()
            .orElseThrow();
        assertEquals(List.of("  ", supplementaryKey, nulKey), List.copyOf(metadata.keySet()));
        assertEquals("", metadata.get("  "));
        assertEquals(supplementaryValue, metadata.get(supplementaryKey));
        assertEquals("last", metadata.get(nulKey));
    }

    @Test
    void maximumContentCountAndEmptyTextRemainOrderedAndDistinct() {
        StringBuilder blocks = new StringBuilder();
        for (int i = 0; i < 256; i++) {
            if (i > 0) {
                blocks.append(',');
            }
            blocks
                .append("{\"type\":\"text\",\"text\":")
                .append(CommandReaderFixtures.quote(i == 0 ? "" : Integer.toString(i)))
                .append('}');
        }
        var content = submit(CommandReaderFixtures.read("{\"input\":{\"content\":[" + blocks + "]}}",
                CommandReaderFixtures.baseContext("SUBMIT")))
            .request()
            .input()
            .content();
        assertEquals(256, content.size());
        for (int i = 0; i < content.size(); i++) {
            assertEquals(i == 0 ? "" : Integer.toString(i),
                    assertInstanceOf(MessageContent.Text.class, content.get(i)).value());
        }
    }

    @Test
    void referenceUrisRetainExactLexicalFormsAndExpiryWithoutAnyResolution() {
        String uri = "https://example.invalid/a/../b%2fc/" + Character.toString(0x4E2D) + "#fragment";
        String descriptor = "{\"type\":\"reference\",\"mediaType\":\"text/plain\",\"uri\":"
                + CommandReaderFixtures.quote(uri) + ",\"expiresAt\":\"0001-01-01T00:00:00.000001Z\"}";
        var value = assertInstanceOf(ResourceDescriptor.Reference.class,
                descriptor(CommandReaderFixtures.read(CommandReaderFixtures.resourceBody(descriptor),
                        CommandReaderFixtures.baseContext("SUBMIT"))));
        assertEquals(uri, value.uri().toString());
        assertEquals(Instant.parse("0001-01-01T00:00:00.000001Z"), value.expiresAt().orElseThrow());
        assertTrue(value.name().isEmpty());
        String prefix = "https://example.invalid/";
        String edge = prefix + "x".repeat(8192 - prefix.length());
        var edgeValue = assertInstanceOf(ResourceDescriptor.Reference.class,
                descriptor(CommandReaderFixtures.read(CommandReaderFixtures.resourceBody(
                                "{\"type\":\"reference\",\"mediaType\":\"text/plain\",\"uri\":" + CommandReaderFixtures.quote(
                                        edge) + "}"), CommandReaderFixtures.baseContext("SUBMIT"))));
        assertEquals(edge, edgeValue.uri().toString());
    }

    @Test
    void canonicalBase64ProducesExactOwnedBinaryDataIncludingZeros() {
        var result = CommandReaderFixtures.read(CommandReaderFixtures.resourceBody(
                        "{\"type\":\"embedded\",\"mediaType\":\"application/octet-stream\",\"dataBase64\":\"AAEC/w==\"}"),
                CommandReaderFixtures.baseContext("SUBMIT"));
        var embedded = assertInstanceOf(ResourceDescriptor.Embedded.class, descriptor(result));
        assertArrayEquals(new byte[] {0, 1, 2, (byte) 255}, embedded.data());
        byte[] obtained = embedded.data();
        Arrays.fill(obtained, (byte) 7);
        assertArrayEquals(new byte[] {0, 1, 2, (byte) 255}, embedded.data());
        assertArrayEquals(new byte[0],
                assertInstanceOf(ResourceDescriptor.Embedded.class,
                        descriptor(CommandReaderFixtures.read(CommandReaderFixtures.resourceBody(
                                        "{\"type\":\"embedded\",\"mediaType\":\"application/octet-stream\",\"dataBase64\":\"\"}"),
                                CommandReaderFixtures.baseContext("SUBMIT"))))
                    .data());
    }

    private static CommandIntentInput.Submit submit(SelectedCommandReader.DecodedCommand result) {
        return assertInstanceOf(CommandIntentInput.Submit.class, result.input());
    }

    private static ResourceDescriptor descriptor(SelectedCommandReader.DecodedCommand result) {
        return assertInstanceOf(MessageContent.Resource.class, submit(result).request().input().content().get(0))
            .descriptor();
    }

    private static void assertFailure(CommandReadException.Reason expected,
            Executable action) {
        var failure = assertThrows(CommandReadException.class, action);
        assertEquals(expected, failure.reason());
        assertEquals(CommandRequestValidationContractTest.message(expected), failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains("canary"));
    }
}
