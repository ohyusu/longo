package io.github.ohyusu.longo.api.wire;

import org.assertj.core.api.Assertions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Submit;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SubmitRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.UserInput;
import io.github.ohyusu.longo.api.session.SessionRef;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Complete expected bytes are pinned Python/RFC inputs, never computed from this Java writer.
 */
class CommandIntentCodecContractTest {
    private static final Properties GOLDEN = load("golden.properties");
    private static final Properties RELATIONS = load("relations.properties");
    private static final Properties BOUNDARY = load("boundary.properties");
    private static final Map<String, CommandIntentInput> FIXTURES = CommandIntentFixtures.all();
    private static final IntentActor ACTOR = new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN);
    private static final SessionRef SESSION = SessionRef.of("scope-A", "session-A");

    @ParameterizedTest
    @MethodSource("goldenCases")
    void allSixTypedKindsMatchCompleteIndependentBytesAndDigest(String identity, CommandIntentInput input) {
        CanonicalMaterial material = CommandIntentCodec.encode(input);
        assertThat(material.bytes()).as(identity + " full canonical bytes").isEqualTo(
                decode(GOLDEN, identity + ".bytes"));
        assertThat(material.digest()).as(identity + " SHA-256").isEqualTo(GOLDEN.getProperty(identity + ".digest"));
        assertThat(material.byteLength()).isEqualTo(Integer.parseInt(GOLDEN.getProperty(identity + ".byteLength")));
    }

    static Stream<Arguments> goldenCases() {
        return FIXTURES
            .entrySet()
            .stream()
            .map(entry -> Arguments.of(entry.getKey(), entry.getValue()));
    }

    @Test
    void everyFrozenGoldenHasAnActualTypedFixtureAndTheVersionIsFixed() {
        Set<String> ids = GOLDEN
            .stringPropertyNames()
            .stream()
            .filter(key -> key.endsWith(".bytes"))
            .map(key -> key.substring(0, key.length() - ".bytes".length()))
            .collect(Collectors.toSet());
        assertThat(ids).hasSize(64).containsExactlyInAnyOrderElementsOf(FIXTURES.keySet());
        assertThat(CommandIntentCodec.INTENT_VERSION).isEqualTo("cfa.command-intent/1");
        assertThat(CommandIntentCodec.MAX_INTENT_BYTES).isEqualTo(1_048_576);
    }

    @ParameterizedTest
    @MethodSource("semanticRelations")
    void presenceAncestryAndOrderedContentFollowTheExplicitEquivalenceRelations(String left, String right, boolean same) {
        CanonicalMaterial first = CommandIntentCodec.encode(FIXTURES.get(left));
        CanonicalMaterial second = CommandIntentCodec.encode(FIXTURES.get(right));
        if (same) {
            assertThat(first.bytes()).as(left + " = " + right).isEqualTo(second.bytes());
            assertThat(first.digest()).isEqualTo(second.digest());
        } else {
            assertThat(first.bytes()).as(left + " != " + right).isNotEqualTo(second.bytes());
            assertThat(first.digest()).isNotEqualTo(second.digest());
        }
    }

    static Stream<Arguments> semanticRelations() {
        return IntStream
            .range(0, Integer.parseInt(RELATIONS.getProperty("count")))
            .mapToObj(index -> Arguments.of(RELATIONS.getProperty(index + ".left"),
                    RELATIONS.getProperty(index + ".right"), RELATIONS.getProperty(index + ".expect").equals("same")));
    }

    @Test
    void entireEscapedUnicodeIntentCanReachExactlyOneMiB() {
        String text = boundaryText();
        CanonicalMaterial material = CommandIntentCodec.encode(minimalSubmit(List.of(MessageContent.text(text))));
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.writeBytes(decode(BOUNDARY, "textExact.prefixBase64"));
        expected.writeBytes(Character
            .toString(Integer.parseInt(BOUNDARY.getProperty("textExact.emojiCodePoint")))
            .getBytes(StandardCharsets.UTF_8));
        expected.writeBytes("\\u0000"
            .repeat(Integer.parseInt(BOUNDARY.getProperty("textExact.nulCount")))
            .getBytes(StandardCharsets.US_ASCII));
        expected.writeBytes("x"
            .repeat(Integer.parseInt(BOUNDARY.getProperty("textExact.asciiCount")))
            .getBytes(StandardCharsets.US_ASCII));
        expected.writeBytes(decode(BOUNDARY, "textExact.suffixBase64"));
        assertThat(expected.size()).isEqualTo(1_048_576);
        assertThat(material.bytes()).isEqualTo(expected.toByteArray());
        assertThat(material.byteLength()).isEqualTo(1_048_576);
        assertThat(material.digest()).isEqualTo(BOUNDARY.getProperty("textExact.digest"));
    }

    @Test
    void oneExtraActualEncodedByteIsRejectedWithoutReturningAMaterial() {
        Submit input = minimalSubmit(List.of(MessageContent.text(boundaryText() + "x")));
        assertThatThrownBy(() -> CommandIntentCodec.encode(input)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void embeddedBoundaryIncludesBase64ExpansionAndTheWholeEnvelope() {
        int rawBytes = Integer.parseInt(BOUNDARY.getProperty("embeddedFits.rawZeroByteCount"));
        ResourceDescriptor.Embedded fits = ResourceDescriptor.embedded("application/octet-stream", new byte[rawBytes]);
        CanonicalMaterial material = CommandIntentCodec.encode(minimalSubmit(List.of(MessageContent.resource(fits))));
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.writeBytes(decode(BOUNDARY, "embeddedFits.prefixBase64"));
        expected.writeBytes("AAAA".repeat(rawBytes / 3).getBytes(StandardCharsets.US_ASCII));
        expected.writeBytes(decode(BOUNDARY, "embeddedFits.suffixBase64"));
        assertThat(material.bytes()).isEqualTo(expected.toByteArray());
        assertThat(material.byteLength()).isEqualTo(Integer.parseInt(BOUNDARY.getProperty("embeddedFits.byteLength")));
        assertThat(material.digest()).isEqualTo(BOUNDARY.getProperty("embeddedFits.digest"));

        int tooMany = Integer.parseInt(BOUNDARY.getProperty("embeddedNextBase64Group.rawZeroByteCount"));
        assertThat(tooMany).isLessThan(1_048_576);
        ResourceDescriptor.Embedded overflow =
                ResourceDescriptor.embedded("application/octet-stream", new byte[tooMany]);
        assertThatThrownBy(() -> CommandIntentCodec.encode(minimalSubmit(List.of(MessageContent.resource(overflow)))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void profile256KiBIsNotTheCanonicalIntentBudget() {
        CanonicalMaterial material =
                CommandIntentCodec.encode(minimalSubmit(List.of(MessageContent.text("x".repeat(300_000)))));
        assertThat(material.byteLength()).isBetween(300_000, 1_048_576);
    }

    @Test
    void aValidUserInputLowerBoundDoesNotExcludeEnvelopeOverhead() {
        UserInput input = new UserInput(List.of(MessageContent.text("x".repeat(1_048_576))), Optional.empty());
        Submit command = new Submit(SESSION, ACTOR,
                new SubmitRequest(input, Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty());
        assertThatThrownBy(() -> CommandIntentCodec.encode(command)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sourceAndReturnedByteMutationCannotChangeAnEncodedMaterialValue() {
        byte[] source = {0, 1, (byte) 254, (byte) 255};
        ResourceDescriptor.Embedded resource =
                ResourceDescriptor.embedded("application/octet-stream", source, Optional.of(" bytes "));
        List<MessageContent> content = new ArrayList<>(List.of(MessageContent.resource(resource)));
        Submit input = minimalSubmit(content);
        CanonicalMaterial first = CommandIntentCodec.encode(input);
        byte[] expected = first.bytes();
        String digest = first.digest();
        source[0] = 99;
        resource.data()[1] = 99;
        content.clear();
        byte[] outward = first.bytes();
        outward[0] = 0;
        assertThat(first.bytes()).isEqualTo(expected);
        assertThat(first.digest()).isEqualTo(digest);
        assertThat(CommandIntentCodec.encode(input).bytes()).isEqualTo(expected);
    }

    @ParameterizedTest
    @MethodSource("invalidMetadataForWire")
    void userInputIsAStructuralSnapshotUntilTheCodecValidatesMetadata(Map<String, String> metadata) {
        UserInput input = new UserInput(List.of(MessageContent.text("hello")), Optional.of(metadata));
        assertThat(input.metadata().orElseThrow()).isEqualTo(metadata);
        Submit command = new Submit(SESSION, ACTOR,
                new SubmitRequest(input, Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty());
        assertThatThrownBy(() -> CommandIntentCodec.encode(command)).isInstanceOf(IllegalArgumentException.class);
    }

    static Stream<Map<String, String>> invalidMetadataForWire() {
        return Stream.of(Map.of("", "value"), Map.of("😀".repeat(65), "value"), Map.of("key", "😀".repeat(4097)),
                Map.of(String.valueOf((char) 0xD800), "value"), Map.of("key", String.valueOf((char) 0xDC00)));
    }

    @ParameterizedTest
    @MethodSource("malformedText")
    void internalMalformedContentIsPreservedByTheSnapshotButRejectedByTheWriter(String raw) {
        MessageContent.Text internal = MessageContent.text(raw);
        Submit input = minimalSubmit(List.of(internal));
        assertThat(((MessageContent.Text) input.request().input().content().get(0)).value()).isEqualTo(raw);
        assertThatThrownBy(() -> CommandIntentCodec.encode(input)).isInstanceOf(IllegalArgumentException.class);
    }

    static Stream<String> malformedText() {
        return Stream.of(String.valueOf((char) 0xD800), String.valueOf((char) 0xDC00),
                new String(new char[] {(char) 0xDC00, (char) 0xD800}), "valid" + (char) 0xD800);
    }

    @Test
    void resourceExpiryPrecisionIsValidatedWhenContentBecomesWire() {
        ResourceDescriptor.Reference resource = new ResourceDescriptor.Reference(URI.create(
                        "https://example.test/resource"), "text/plain", Optional.of(Instant.EPOCH.plusNanos(1)),
                Optional.empty());
        Submit input = minimalSubmit(List.of(MessageContent.resource(resource)));
        assertThatThrownBy(() -> CommandIntentCodec.encode(input)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void materialDiagnosticsAndControlledErrorsDoNotExposeBusinessText() {
        String secret = "SECRET_BODY_FOR_DIAGNOSTIC_CONTRACT";
        CanonicalMaterial material = CommandIntentCodec.encode(minimalSubmit(List.of(MessageContent.text(secret))));
        assertThat(material.toString()).doesNotContain(secret, "subject-A", "scope-A", "session-A");
        assertThatThrownBy(() -> CommandIntentCodec.encode(null)).isInstanceOf(NullPointerException.class);
        String malformedSecret = secret + (char) 0xD800;
        Throwable failure = Assertions.catchThrowable(() -> CommandIntentCodec.encode(
                minimalSubmit(List.of(MessageContent.text(malformedSecret)))));
        assertThat(failure).isInstanceOf(IllegalArgumentException.class);
        for (Throwable current = failure; current != null; current = current.getCause()) {
            assertThat(String.valueOf(current.getMessage())).doesNotContain(secret);
        }
    }

    private static Submit minimalSubmit(List<MessageContent> content) {
        return new Submit(SESSION, ACTOR,
                new SubmitRequest(new UserInput(content, Optional.empty()), Optional.empty(), OptionalLong.empty(),
                        Optional.empty()), Optional.empty());
    }

    private static String boundaryText() {
        return Character.toString(Integer.parseInt(BOUNDARY.getProperty("textExact.emojiCodePoint")))
                + String.valueOf((char) 0).repeat(Integer.parseInt(BOUNDARY.getProperty("textExact.nulCount")))
                + "x".repeat(Integer.parseInt(BOUNDARY.getProperty("textExact.asciiCount")));
    }

    private static byte[] decode(Properties properties, String key) {
        return Base64.getDecoder().decode(properties.getProperty(key));
    }

    private static Properties load(String name) {
        Properties properties = new Properties();
        try (InputStream input = CommandIntentCodecContractTest.class.getResourceAsStream("/s1b-oracle/" + name)) {
            if (input == null) {
                throw new IllegalStateException("Missing frozen independent S1b oracle");
            }
            properties.load(input);
            return properties;
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to read frozen independent S1b oracle", failure);
        }
    }
}
