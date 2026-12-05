package io.github.ohyusu.longo.api.wire;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Submit;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SubmitRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.UserInput;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserInputCodecContractTest {
    private static final Properties BOUNDARY = boundary();

    @ParameterizedTest
    @MethodSource("goldenInputs")
    void exactInputAndEmbeddedIntentMatchIndependentCanonicalBytes(String name, UserInput input) throws Exception {
        byte[] expected = resource(name + ".json");
        CanonicalMaterial encoded = CommandIntentCodec.encodeUserInput(input);
        assertThat(encoded.bytes()).isEqualTo(expected);
        assertThat(encoded.byteLength()).isEqualTo(expected.length);
        assertThat(encoded.digest())
            .isEqualTo("sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(expected)));
        assertThat(CommandIntentCodec.encode(submit(input)).bytes()).isEqualTo(resource(name + ".intent.json"));
    }

    static Stream<Arguments> goldenInputs() {
        String special = " " + Character.toString(0) + "é汉😀\t\n ";
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("\ue000", "private-use");
        metadata.put("😀", "astral");
        metadata.put("a", "nul:" + Character.toString(0));
        List<MessageContent> ordered = List.of(MessageContent.text("start"),
                MessageContent.resource(ResourceDescriptor.embedded("application/octet-stream",
                        new byte[] {0, (byte) 255, 1}, Optional.of("data.bin"))),
                MessageContent.text(Character.toString(0) + "😀"),
                MessageContent.resource(
                        new ResourceDescriptor.Reference(URI.create("https://example.invalid/a%2Fb?x=1"), "text/plain",
                                Optional.empty(), Optional.of("source"))));
        return Stream.of(Arguments.of("absent-metadata",
                        new UserInput(List.of(MessageContent.text(special)), Optional.empty())),
                Arguments.of("empty-metadata",
                        new UserInput(List.of(MessageContent.text(special)), Optional.of(Map.of()))),
                Arguments.of("metadata-order",
                        new UserInput(List.of(MessageContent.text("keys")), Optional.of(metadata))),
                Arguments.of("ordered-content", new UserInput(ordered, Optional.of(Map.of("tag", "原文")))));
    }

    @Test
    void inputCanReachItsStructuralBoundWhileFullIntentStillAccountsForEnvelopeBytes() {
        UserInput input = textInput(boundaryText());
        CanonicalMaterial encoded = CommandIntentCodec.encodeUserInput(input);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.writeBytes(resource("text-prefix.bin"));
        expected.writeBytes("😀".getBytes(StandardCharsets.UTF_8));
        expected.writeBytes("\\u0000".repeat(integer("nulCount")).getBytes(StandardCharsets.US_ASCII));
        expected.writeBytes("x".repeat(integer("asciiCount")).getBytes(StandardCharsets.US_ASCII));
        expected.writeBytes(resource("text-suffix.bin"));
        assertThat(expected.size()).isEqualTo(1_048_576);
        assertThat(encoded.bytes()).isEqualTo(expected.toByteArray());
        assertThat(encoded.byteLength()).isEqualTo(integer("byteLength"));
        assertThat(encoded.digest()).isEqualTo(BOUNDARY.getProperty("digest"));
        assertThatThrownBy(() -> CommandIntentCodec.encode(submit(input))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void oneExtraCanonicalByteCannotPassTheInputBound() {
        UserInput overflow = textInput(boundaryText() + "x");
        assertThatThrownBy(() -> CommandIntentCodec.encodeUserInput(overflow)).isInstanceOf(
                IllegalArgumentException.class);
    }

    @Test
    void perSessionProfileLimitIsAnAdmissionDecisionRatherThanAnEncodingDefault() {
        CanonicalMaterial encoded = CommandIntentCodec.encodeUserInput(textInput("x".repeat(300_000)));
        assertThat(encoded.byteLength()).isEqualTo(integer("ascii300kLength")).isGreaterThan(262_144);
    }

    private static UserInput textInput(String text) {
        return new UserInput(List.of(MessageContent.text(text)), Optional.empty());
    }

    private static String boundaryText() {
        return "😀" + Character.toString(0).repeat(integer("nulCount")) + "x".repeat(integer("asciiCount"));
    }

    private static int integer(String name) {
        return Integer.parseInt(BOUNDARY.getProperty(name));
    }

    private static Submit submit(UserInput input) {
        return new Submit(SessionRef.of("scope-A", "session-A"),
                new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                new SubmitRequest(input, Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty());
    }

    private static byte[] resource(String name) {
        try (InputStream stream = UserInputCodecContractTest.class.getResourceAsStream("/user-input-codec/" + name)) {
            if (stream == null) {
                throw new AssertionError("Missing independent fixture: " + name);
            }
            return stream.readAllBytes();
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Properties boundary() {
        Properties values = new Properties();
        try {
            values.load(new ByteArrayInputStream(resource("boundary.properties")));
            return values;
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }
}
