package io.github.ohyusu.longo.protocol.decode;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.session.ModelProgressResponse;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ModelProgressReaderContractTest {
    private static final TurnRef TURN = TurnRef.of(SessionRef.of("scope", "session"), "turn");
    private static final ModelProgressResponse VALUE = new ModelProgressResponse(TURN,
            Optional.of(new ModelProgressResponse.Preview("observation", Long.MAX_VALUE, "你好 🌍", true, true)));

    @Test void exactWideSequenceAndUnicodeRoundTripWithoutDeclaringFinality() {
        byte[] wire = SessionObservationCodec.encode(VALUE).bytes();
        assertEquals(VALUE, ObservationReader.modelProgress(wire));
        String json = new String(wire, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"throughSequence\":\"9223372036854775807\""));
        assertFalse(json.contains("\"status\""));
        assertFalse(json.contains("\"result\""));
        assertFalse(json.contains("\"cursor\""));
    }

    @Test void absentPreviewIsAnAuthorizedObservationWithoutAnAvailabilityOrOutcomeClaim() {
        var unavailable = ModelProgressResponse.unavailable(TURN);
        String json = new String(SessionObservationCodec.encode(unavailable).bytes(), StandardCharsets.UTF_8);
        assertFalse(json.contains("preview"));
        assertEquals(unavailable, ObservationReader.modelProgress(json.getBytes(StandardCharsets.UTF_8)));
    }

    @Test void rejectsUnknownFieldsNullPreviewNoncanonicalSequenceAndOutcomeClaims() {
        String json = new String(SessionObservationCodec.encode(VALUE).bytes(), StandardCharsets.UTF_8);
        for (String invalid : List.of(
                json.replace("\"observationClosed\":true", "\"observationClosed\":true,\"status\":\"COMPLETED\""),
                json.replace("\"throughSequence\":\"9223372036854775807\"", "\"throughSequence\":1"),
                json.replace("\"throughSequence\":\"9223372036854775807\"", "\"throughSequence\":\"-1\""),
                json.replace("\"throughSequence\":\"9223372036854775807\"", "\"throughSequence\":\"01\""),
                json.replace("\"observationClosed\":true", "\"observationClosed\":\"true\""),
                "{\"apiVersion\":\"1\",\"turnRef\":{\"sessionRef\":{\"scope\":\"scope\",\"sessionId\":\"session\"},\"turnId\":\"turn\"},\"preview\":null}")) {
            assertThrows(ObservationReadException.class, () -> ObservationReader.modelProgress(invalid.getBytes(StandardCharsets.UTF_8)), invalid);
        }
    }

    @Test void observationIdentityUsesExactOpaqueSyntaxWithoutTrimmingAcrossJavaAndTypescript() {
        var longest = new ModelProgressResponse(TURN, Optional.of(new ModelProgressResponse.Preview("x".repeat(256), 0, "", false, false)));
        assertEquals(longest, ObservationReader.modelProgress(SessionObservationCodec.encode(longest).bytes()));
        String valid = new String(SessionObservationCodec.encode(VALUE).bytes(), StandardCharsets.UTF_8);
        for (String identity : List.of("", " observation", "observation ", "../private", "观察", "x".repeat(257))) {
            assertThrows(IllegalArgumentException.class, () -> new ModelProgressResponse.Preview(identity, 0, "", false, false));
            String invalid = valid.replace("\"observationId\":\"observation\"", "\"observationId\":\"" + identity + "\"");
            assertThrows(ObservationReadException.class, () -> ObservationReader.modelProgress(invalid.getBytes(StandardCharsets.UTF_8)));
        }
    }

    @Test void oversizedTextIsRejectedBeforeItBecomesAPreview() {
        assertThrows(IllegalArgumentException.class, () -> new ModelProgressResponse.Preview("id", 0, "x".repeat(65537), false, false));
        String json = new String(SessionObservationCodec.encode(VALUE).bytes(), StandardCharsets.UTF_8)
                .replace("你好 🌍", "x".repeat(65537));
        assertThrows(ObservationReadException.class, () -> ObservationReader.modelProgress(json.getBytes(StandardCharsets.UTF_8)));
    }
}
