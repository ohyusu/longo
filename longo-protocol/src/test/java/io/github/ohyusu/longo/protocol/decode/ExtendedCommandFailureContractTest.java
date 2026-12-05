package io.github.ohyusu.longo.protocol.decode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ExtendedCommandFailureContractTest {
    private static final SessionRef SESSION = SessionRef.of("scope", "session");
    private static final TurnRef TURN = TurnRef.of(SESSION, "turn");
    private static final CommandIntentInput.IntentActor ACTOR =
            new CommandIntentInput.IntentActor("issuer", "subject", CommandIntentInput.ActorKind.HUMAN);
    private static final String CANARY = "private-command-input-canary";

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidRequests")
    void semanticRejectionsKeepTheSelectedReadersFixedInputFreeFailure(
            String name, CommandReadContext context, String body) {
        var document = StrictJsonReader.read(body.getBytes(StandardCharsets.UTF_8),
                SelectedCommandReader.MAX_REQUEST_BYTES);

        var failure = assertThrows(CommandReadException.class,
                () -> SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(document, context));

        assertEquals(CommandReadException.Reason.INVALID_REQUEST, failure.reason(), name);
        assertEquals("Command request does not match the selected contract", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains(CANARY));
    }

    static Stream<Arguments> invalidRequests() {
        var update = new CommandReadContext.UpdateSession(SESSION, ACTOR, Optional.empty());
        var pause = new CommandReadContext.PauseTurn(TURN, ACTOR, Optional.empty());
        var resume = new CommandReadContext.ResumeTurn(TURN, ACTOR, Optional.empty());
        var submitChild = new CommandReadContext.SubmitChild(TURN, ACTOR, Optional.empty());
        var settleChild = new CommandReadContext.SettleChildWork(TURN, ACTOR, Optional.empty());
        return Stream.of(
                Arguments.of("empty update", update, "{\"expectedRevision\":\"0\"}"),
                Arguments.of("out-of-range update", update,
                        "{\"expectedRevision\":\"0\",\"maxProviderTurns\":\"0\"}"),
                Arguments.of("conflicting update", update,
                        "{\"expectedRevision\":\"0\",\"maxToolCalls\":\"1\",\"resetFields\":[\"maxToolCalls\"]}"),
                Arguments.of("unknown reset field", update,
                        "{\"expectedRevision\":\"0\",\"resetFields\":[\"" + CANARY + "\"]}"),
                Arguments.of("empty pause reason", pause, "{\"reason\":\"\"}"),
                Arguments.of("oversized pause reason", pause, "{\"reason\":\"" + "x".repeat(513) + "\"}"),
                Arguments.of("resume cause in another scope", resume, resumeBody("other-scope", "turn")),
                Arguments.of("resume cause targets another turn", resume, resumeBody("scope", "other-turn")),
                Arguments.of("invalid child target digest", submitChild,
                        "{\"destination\":{\"kind\":\"NEW_SESSION\",\"target\":{\"targetId\":\"child\","
                                + "\"bindingRef\":\"" + CANARY + "\"}},"
                                + "\"submission\":{\"input\":{\"content\":[{\"type\":\"text\",\"text\":\"hello\"}]}}}"),
                Arguments.of("empty child settlement", settleChild,
                        "{\"expectedWorkRevision\":\"1\",\"items\":[]}"),
                Arguments.of("unknown child disposition", settleChild,
                        "{\"expectedWorkRevision\":\"1\",\"items\":[{\"workCommand\":{\"scope\":\"scope\","
                                + "\"commandId\":\"work\"},\"disposition\":\"" + CANARY
                                + "\",\"reasonCode\":\"declined\"}]}"));
    }

    private static String resumeBody(String commandScope, String turnId) {
        return "{\"causeRef\":{\"turnRef\":{\"sessionRef\":{\"scope\":\"scope\",\"sessionId\":\"session\"},"
                + "\"turnId\":\"" + turnId + "\"},\"pauseCommandRef\":{\"scope\":\"" + commandScope
                + "\",\"commandId\":\"pause\"}}}";
    }
}
