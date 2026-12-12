package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.session.SessionConfiguration;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SubmissionBoundaryTest {
    private static final SessionRef SESSION = SessionRef.of("scope", "session");

    @Test
    void plainDecimalPrecisionIsValidatedBeforeEitherEncodingCanLoseRoundTrip() {
        var budget = new BigDecimal("9".repeat(37) + "E+1");
        var limits = RunLimits.builder().maxCost(budget).build();
        var config = SessionConfiguration.initial(SESSION, limits);
        assertEquals(0, AgentRunLimitsCodec.decode(AgentRunLimitsCodec.encode(limits)).maxCost().compareTo(budget));
        assertEquals(0, SessionConfigurationReader.read(config.bytes(), config.digest()).runLimits().maxCost().compareTo(budget));
        assertThrows(IllegalArgumentException.class,
                () -> RunLimits.builder().maxCost(new BigDecimal("9".repeat(38) + "E+1")).build());
    }

    @Test
    void childAndDirectSubmissionsAgreeOnRepresentableAndInvalidResourceNames() {
        var actor = new IntentActor("issuer", "subject", ActorKind.HUMAN);
        var direct = new CommandReadContext.Submit(SESSION, actor, Optional.empty());
        var child = new CommandReadContext.SubmitChild(TurnRef.of(SESSION, "turn"), actor, Optional.empty());
        for (int count : new int[]{512, 513, 1024, 1025}) {
            var body = """
                    {"input":{"content":[{"type":"resource","descriptor":{"type":"embedded",
                    "mediaType":"text/plain","dataBase64":"YQ==","name":"%s"}}]}}
                    """.formatted("🌱".repeat(count));
            var nested = """
                    {"destination":{"kind":"NEW_SESSION","target":{"targetId":"demo",
                    "bindingRef":"sha256:%s"}},"submission":%s}
                    """.formatted("0".repeat(64), body);
            var expected = count == 512 ? null : count > 1024 ? CommandReadException.Reason.INVALID_REQUEST
                    : CommandReadException.Reason.CONTENT_REPRESENTATION_UNAVAILABLE;
            assertEquals(expected, read(body, direct));
            assertEquals(expected, read(nested, child));
        }
    }

    private static CommandReadException.Reason read(String body, CommandReadContext context) {
        var document = StrictJsonReader.read(body.getBytes(StandardCharsets.UTF_8), 1_048_576);
        try {
            SelectedCommandReader.forVersion("cfa.command-intent/1").read(document, context);
            return null;
        } catch (CommandReadException e) {
            return e.reason();
        }
    }
}
