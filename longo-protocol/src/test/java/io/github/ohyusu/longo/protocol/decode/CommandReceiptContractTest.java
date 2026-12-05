package io.github.ohyusu.longo.protocol.decode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class CommandReceiptContractTest {
    static Stream<String> variants() {
        return Stream.of("create", "submit", "cancel", "respond", "close", "seal");
    }

    @ParameterizedTest
    @MethodSource("variants")
    void matchesIndependentCanonicalReceiptAndEnvelope(String variant) throws IOException {
        byte[] bytes = fixture(variant);
        var receipt = CommandReceiptReader.read(bytes);
        assertThat(CommandReceiptCodec.encode(receipt).bytes()).isEqualTo(bytes);
        byte[] envelope = fixture(variant + "-accepted");
        assertThat(CommandReceiptCodec.encodeAccepted(receipt).bytes()).isEqualTo(envelope);
        assertThat(CommandReceiptReader.readAccepted(envelope)).isEqualTo(receipt);
        assertThat(receipt.toString()).doesNotContain("child-scope", "command-1");
    }

    @Test
    void rejectsWrongKindTargetAndMutableOrUnknownReceiptFields() throws IOException {
        String receipt = new String(fixture("submit"), StandardCharsets.UTF_8);
        for (String invalid :
                new String[] {receipt.replace("\"kind\":\"SUBMIT\"", "\"kind\":\"CANCEL_TURN\""),
                receipt.replace("\"scope\":\"child-scope\",\"sessionId\"", "\"scope\":\"another\"," + "\"sessionId\""),
                receipt.replace("\"admittedRevision\":\"2\"", "\"admittedRevision\":2"),
                receipt.replace(".000001Z", ".0000011Z"),
                receipt.replace("\"result\":", "\"disposition\":\"APPLIED\",\"result\":"),
                receipt.replace("\"kind\":\"SUBMIT\"", "\"kind\":\"SUBMIT\",\"kind\":\"SUBMIT\"")}) {
            assertThatThrownBy(() -> CommandReceiptReader.read(invalid.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ReceiptReadException.class);
        }
    }

    @Test
    void preservesVersionAndRequiredSemanticFailuresWithoutRawData() throws IOException {
        String receipt = new String(fixture("submit-accepted"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> CommandReceiptReader.readAccepted(receipt
            .replace("\"apiVersion\":\"1\"", "\"apiVersion\":\"2\"")
            .getBytes(StandardCharsets.UTF_8)))
            .isInstanceOfSatisfying(ReceiptReadException.class, failure -> assertThat(failure.reason())
                .isEqualTo(ReceiptReadException.Reason.UNSUPPORTED_API_VERSION));
        assertThatThrownBy(() -> CommandReceiptReader.readAccepted(receipt
            .replace("cfa.command-intent/1", "cfa.command-intent/2")
            .getBytes(StandardCharsets.UTF_8)))
            .isInstanceOfSatisfying(ReceiptReadException.class, failure -> assertThat(failure.reason())
                .isEqualTo(ReceiptReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS));
    }

    @Test
    void rejectsOriginalInputOverTheBoundBeforeReading() {
        assertThatThrownBy(() -> CommandReceiptReader.read(new byte[CommandReceiptCodec.MAX_BYTES + 1]))
            .isInstanceOfSatisfying(ReceiptReadException.class, failure -> assertThat(failure.reason())
                .isEqualTo(ReceiptReadException.Reason.BYTE_LIMIT));
    }

    private static byte[] fixture(String name) throws IOException {
        try (var input = CommandReceiptContractTest.class.getResourceAsStream("/receipt-contract/" + name + ".json")) {
            if (input == null) {
                throw new IOException("Missing receipt fixture");
            }
            return input.readAllBytes();
        }
    }
}
