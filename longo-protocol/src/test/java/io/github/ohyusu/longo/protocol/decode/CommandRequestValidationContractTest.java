package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.content.MessageContent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class CommandRequestValidationContractTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("fixedRejections")
    void closedShapesScalarsAndRepresentationGapsHaveTheirDeclaredFailure(String id, String kind,
            CommandReadException.Reason reason, byte[] request) {
        var document = CommandReaderFixtures.raw(request);
        var failure = assertThrows(CommandReadException.class,
                () -> SelectedCommandReader
                    .forVersion(CommandReaderFixtures.VERSION)
                    .read(document, CommandReaderFixtures.baseContext(kind)), id);
        assertEquals(reason, failure.reason(), id);
        assertEquals(message(reason), failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains("canary"));
        assertFalse(failure.toString().contains("tools.jackson"));
        assertFalse(failure.toString().contains("example.invalid"));
    }

    static Stream<Arguments> fixedRejections() {
        var source = CommandReaderFixtures.REJECTIONS;
        return CommandReaderFixtures
            .ids(source)
            .stream()
            .map(id -> Arguments.of(id, source.getProperty(id + ".kind"),
                    CommandReadException.Reason.valueOf(source.getProperty(id + ".reason")),
                    CommandReaderFixtures.bytes(source, id + ".body")));
    }

    static String message(CommandReadException.Reason reason) {
        return switch (reason) {
            case INTENT_VERSION_UNAVAILABLE -> "Selected intent version is unavailable";
            case REQUEST_TOO_LARGE -> "Command request exceeds the byte limit";
            case INVALID_REQUEST -> "Command request does not match the selected contract";
            case CONTENT_REPRESENTATION_UNAVAILABLE -> "Command content cannot be represented by the current "
                    + "implementation";
            case INTENT_NORMALIZATION_FAILED -> "Command intent could not be normalized within the selected contract";
        };
    }

    @Test
    void numberLexemesRemainSyntaxValuesButCannotBecomeRequestCounts() {
        var document = CommandReaderFixtures.raw(CommandReaderFixtures.utf8(
                "{\"expectedRevision\":1e400,\"decision\":{\"kind\":\"REJECT\",\"reasonCode\":\"no\"}}"));
        assertEquals("1e400",
                assertInstanceOf(RawJsonValue.NumberValue.class,
                        document.root().member("expectedRevision").orElseThrow()).lexeme());
        var failure = assertThrows(CommandReadException.class, () -> SelectedCommandReader
            .forVersion(CommandReaderFixtures.VERSION)
            .read(document, CommandReaderFixtures.baseContext("RESPOND")));
        assertEquals(CommandReadException.Reason.INVALID_REQUEST, failure.reason());
        assertNull(failure.getCause());
    }

    @Test
    void rawDuplicateAndMalformedUnicodeFailBeforeRequestInterpretation() {
        String slash = Character.toString(92);
        String duplicate = "{\"input\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
                + "\"metadata\":{\"a\":\"one\",\"" + slash + "u0061\":\"two\"}}}";
        String malformed = "{\"input\":{\"content\":[{\"type\":\"text\",\"text\":\"" + slash + "uD800\"}]}}";
        for (String raw : new String[] {duplicate, malformed}) {
            var failure = assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(CommandReaderFixtures.utf8(
                            raw), CommandReaderFixtures.CAP));
            assertEquals(WireDecodeException.Reason.INVALID_JSON, failure.reason());
            assertNull(failure.getCause());
        }
    }

    @Test
    void legalEscapedSupplementaryTextAndNulHaveExactValues() {
        String slash = Character.toString(92);
        String body = "{\"input\":{\"content\":[{\"type\":\"text\",\"text\":\"" + slash + "uD83D" + slash + "uDE00"
                + slash + "u0000\"}]}}";
        var submit = assertInstanceOf(CommandIntentInput.Submit.class,
                CommandReaderFixtures.read(body, CommandReaderFixtures.baseContext("SUBMIT")).input());
        var part = assertInstanceOf(MessageContent.Text.class,
                submit.request().input().content().get(0));
        assertEquals(CommandReaderFixtures.emoji(1) + Character.toString(0), part.value());
    }

    @Test
    void schemaLimitsDoNotInventCurrentProfileCrossFieldRules() {
        String body =
                "{\"requestedLimits\":{\"maxAcceptedTurns\":\"1\",\"maxQueuedTurns\":\"2\","
                + "\"maxInputBytesPerCommand\":\"9223372036854775807\"}}";
        var create = assertInstanceOf(CommandIntentInput.CreateSession.class,
                CommandReaderFixtures.read(body, CommandReaderFixtures.baseContext("CREATE_SESSION")).input());
        var limits = create.request().requestedLimits().orElseThrow();
        assertEquals(1, limits.maxAcceptedTurns().orElseThrow());
        assertEquals(2, limits.maxQueuedTurns().orElseThrow());
        assertEquals(Long.MAX_VALUE, limits.maxInputBytesPerCommand().orElseThrow());
        assertTrue(create.request().releaseRef().isEmpty());
    }
}
