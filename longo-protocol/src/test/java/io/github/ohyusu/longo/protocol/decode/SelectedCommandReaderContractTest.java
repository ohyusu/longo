package io.github.ohyusu.longo.protocol.decode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class SelectedCommandReaderContractTest {
    @ParameterizedTest(name = "{0} / {1}")
    @MethodSource("goldenInputs")
    void sixCommandsMatchFrozenIndependentBytesAndDigests(String id, String expression) {
        byte[] request = CommandReaderFixtures.bytes(CommandReaderFixtures.REQUESTS, id + "." + expression);
        var document = CommandReaderFixtures.raw(request);
        var result = SelectedCommandReader
            .forVersion(CommandReaderFixtures.VERSION)
            .read(document, CommandReaderFixtures.context(id));
        byte[] expected = CommandReaderFixtures.bytes(CommandReaderFixtures.GOLDEN, id + ".bytes");
        assertArrayEquals(expected, result.canonicalIntent().bytes());
        assertEquals(Integer.parseInt(CommandReaderFixtures.GOLDEN.getProperty(id + ".byteLength")),
                result.canonicalIntent().byteLength());
        assertEquals(CommandReaderFixtures.GOLDEN.getProperty(id + ".digest"), result.canonicalIntent().digest());
        assertEquals(CommandReaderFixtures.sha256(expected), result.canonicalIntent().digest());
        String kind = CommandReaderFixtures.REQUESTS.getProperty(id + ".kind");
        switch (kind) {
            case "CREATE_SESSION" -> assertInstanceOf(CommandIntentInput.CreateSession.class, result.input());
            case "SUBMIT" -> assertInstanceOf(CommandIntentInput.Submit.class, result.input());
            case "CANCEL_TURN" -> assertInstanceOf(CommandIntentInput.CancelTurn.class, result.input());
            case "RESPOND" -> assertInstanceOf(CommandIntentInput.Respond.class, result.input());
            case "CLOSE_NEW_WORK" -> assertInstanceOf(CommandIntentInput.CloseNewWork.class, result.input());
            case "SEAL_COMMANDS" -> assertInstanceOf(CommandIntentInput.SealCommands.class, result.input());
            default -> throw new AssertionError();
        }
        if (result.input() instanceof CommandIntentInput.Submit submit) {
            var rawInput =
                    assertInstanceOf(RawJsonValue.ObjectValue.class, document.root().member("input").orElseThrow());
            if (rawInput.member("metadata").isPresent()) {
                var metadata =
                        assertInstanceOf(RawJsonValue.ObjectValue.class, rawInput.member("metadata").orElseThrow());
                var actual = submit.request().input().metadata().orElseThrow();
                assertEquals(List.copyOf(metadata.members().keySet()), List.copyOf(actual.keySet()));
                metadata
                    .members()
                    .forEach((key, value) -> assertEquals(assertInstanceOf(RawJsonValue.StringValue.class, value)
                                .value(), actual.get(key)));
            } else {
                assertTrue(submit.request().input().metadata().isEmpty());
            }
        }
    }

    static Stream<Arguments> goldenInputs() {
        return CommandReaderFixtures
            .ids(CommandReaderFixtures.REQUESTS)
            .stream()
            .flatMap(id -> Stream
                .of("body", "variant")
                .map(expression -> Arguments.of(id, expression)));
    }

    @Test
    void presenceAndGuaranteeInputOrderAreNotReplacedByDefaultsOrCanonicalOrder() {
        var minimal = assertInstanceOf(CommandIntentInput.CreateSession.class,
                CommandReaderFixtures.golden("create-minimal").input())
            .request();
        assertTrue(minimal.releaseRef().isEmpty());
        assertTrue(minimal.requiredGuarantees().isEmpty());
        assertTrue(minimal.requestedLimits().isEmpty());
        var emptyGuarantees = assertInstanceOf(CommandIntentInput.CreateSession.class,
                CommandReaderFixtures.golden("create-guarantees-empty").input())
            .request()
            .requiredGuarantees();
        assertTrue(emptyGuarantees.isPresent());
        assertTrue(emptyGuarantees.orElseThrow().isEmpty());
        var emptyLimits = assertInstanceOf(CommandIntentInput.CreateSession.class,
                CommandReaderFixtures.golden("create-limits-empty").input())
            .request()
            .requestedLimits()
            .orElseThrow();
        assertTrue(emptyLimits.maxAcceptedTurns().isEmpty());
        assertTrue(emptyLimits.maxQueuedTurns().isEmpty());
        assertTrue(emptyLimits.maxInputBytesPerCommand().isEmpty());
        var reversed = assertInstanceOf(CommandIntentInput.CreateSession.class,
                CommandReaderFixtures.golden("create-all-reversed").input())
            .request()
            .requiredGuarantees()
            .orElseThrow();
        assertEquals(List.of("z.future-guarantee", "a.guarantee"),
                reversed.stream().map(CommandIntentInput.RequiredGuarantee::id).toList());
        assertThrows(UnsupportedOperationException.class, () -> reversed.clear());
        var absent = assertInstanceOf(CommandIntentInput.Submit.class,
                CommandReaderFixtures.golden("submit-minimal").input())
            .request();
        var explicit = assertInstanceOf(CommandIntentInput.Submit.class,
                CommandReaderFixtures.golden("submit-history-explicit-serial").input())
            .request();
        assertTrue(absent.history().isEmpty());
        assertTrue(absent.expectedConfigRevision().isEmpty());
        assertInstanceOf(CommandIntentInput.SerialCommittedAtStart.class, explicit.history().orElseThrow());
        assertTrue(assertInstanceOf(CommandIntentInput.Submit.class,
                CommandReaderFixtures.golden("submit-metadata-empty").input())
            .request()
            .input()
            .metadata()
            .orElseThrow()
            .isEmpty());
        assertEquals(0,
                assertInstanceOf(CommandIntentInput.Submit.class,
                        CommandReaderFixtures.golden("submit-config-zero").input())
                    .request()
                    .expectedConfigRevision()
                    .orElseThrow());
    }

    @Test
    void contextsPreserveCompleteAncestorsAndDelegationWithoutGrantingAuthority() {
        var session = SessionRef.of("canary_scope", "canary_session");
        var turn = TurnRef.of(session, "canary_turn");
        var interaction = InteractionRef.of(turn, "canary_interaction");
        var actor =
                new CommandIntentInput.IntentActor("canary_issuer", "canary_subject",
                        CommandIntentInput.ActorKind.SERVICE);
        var delegation = Optional.of(
                new CommandIntentInput.IntentDelegation("canary_delegator", "canary_grant", 0,
                        "sha256:" + "a".repeat(64)));
        List<CommandReadContext> contexts = List.of(new CommandReadContext.Create("canary_parent", actor, delegation),
                new CommandReadContext.Submit(session, actor, delegation),
                new CommandReadContext.Cancel(turn, actor, delegation),
                new CommandReadContext.Respond(interaction, actor, delegation),
                new CommandReadContext.CloseNewWork(session, actor, delegation),
                new CommandReadContext.SealCommands(session, actor, delegation));
        for (CommandReadContext context : contexts) {
            assertEquals(actor, context.actor());
            assertEquals(delegation, context.delegation());
            assertFalse(context.toString().contains("canary"));
            assertTrue(context.toString().endsWith("[redacted]"));
        }
        var submitted = assertInstanceOf(CommandIntentInput.Submit.class,
                CommandReaderFixtures.read(CommandReaderFixtures.textBody("canary_body"), contexts.get(1)).input());
        assertEquals(session, submitted.target());
        assertEquals(delegation, submitted.delegation());
        assertEquals(actor, submitted.actor());
        String responseBody = new String(Base64
                    .getDecoder()
                    .decode(
                            "eyJleHBlY3RlZFJldmlzaW9uIjoiMSIsImRlY2lzaW9uIjp7ImtpbmQiOiJSRUpFQ1QiLCJyZWFzb25Db2RlIjoibm8ifX0="),
                StandardCharsets.UTF_8);
        var responded = assertInstanceOf(CommandIntentInput.Respond.class,
                CommandReaderFixtures.read(responseBody, contexts.get(3)).input());
        assertEquals(interaction, responded.target());
        assertNotEquals(CommandReaderFixtures.golden("cancel-minimal").canonicalIntent().digest(),
                CommandReaderFixtures.golden("cancel-other-scope").canonicalIntent().digest());
        assertNotEquals(CommandReaderFixtures.golden("respond-approve").canonicalIntent().digest(),
                CommandReaderFixtures.golden("respond-other-turnId").canonicalIntent().digest());
    }

    @ParameterizedTest
    @MethodSource("unavailableVersions")
    void exactVersionSelectionNeverAliasesOrFallsBack(String version) {
        var failure = assertThrows(CommandReadException.class, () -> SelectedCommandReader.forVersion(version));
        assertEquals(CommandReadException.Reason.INTENT_VERSION_UNAVAILABLE, failure.reason());
        assertEquals("Selected intent version is unavailable", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains("canary"));
    }

    static Stream<String> unavailableVersions() {
        return Stream.of("", " cfa.command-intent/1", "cfa.command-intent/1 ", "CFA.command-intent/1",
                "cfa.command-intent/2", "cfa.command-intent/1-draft", "1", "1-draft", "compileflow-agent.command/v1",
                "canary_future_version");
    }

    @Test
    void nullParametersAndMalformedTrustedContextAreCallerErrors() {
        assertThrows(NullPointerException.class, () -> SelectedCommandReader.forVersion(null));
        var reader = SelectedCommandReader.forVersion(CommandReaderFixtures.VERSION);
        var context = CommandReaderFixtures.baseContext("CANCEL_TURN");
        assertThrows(NullPointerException.class, () -> reader.read(null, context));
        assertThrows(NullPointerException.class, () -> reader.read(CommandReaderFixtures.raw(CommandReaderFixtures.utf8(
                        "{}")), null));
        var actor = context.actor();
        assertThrows(NullPointerException.class, () -> new CommandReadContext.Create(null, actor, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new CommandReadContext.Create("bad scope", actor,
                Optional.empty()));
        assertThrows(NullPointerException.class, () -> new CommandReadContext.Submit(null, actor, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new CommandReadContext.Cancel(null, actor, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new CommandReadContext.Respond(null, actor, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new CommandReadContext.CloseNewWork(null, actor, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new CommandReadContext.SealCommands(null, actor, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new CommandReadContext.Create("scope", null, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new CommandReadContext.Create("scope", actor, null));
    }

    @Test
    void successfulResultAndRawSourceAreImmutableAndRedacted() {
        byte[] source = CommandReaderFixtures.bytes(CommandReaderFixtures.REQUESTS, "submit-metadata-exact.body");
        var document = CommandReaderFixtures.raw(source);
        Arrays.fill(source, (byte) 0);
        var reader = SelectedCommandReader.forVersion(CommandReaderFixtures.VERSION);
        assertEquals(CommandReaderFixtures.VERSION, reader.intentVersion());
        assertEquals("SelectedCommandReader[redacted]", reader.toString());
        var result = reader.read(document, CommandReaderFixtures.context("submit-metadata-exact"));
        assertEquals("DecodedCommand[redacted]", result.toString());
        byte[] leaked = result.canonicalIntent().bytes();
        Arrays.fill(leaked, (byte) 0);
        assertArrayEquals(CommandReaderFixtures.bytes(CommandReaderFixtures.GOLDEN, "submit-metadata-exact.bytes"),
                result.canonicalIntent().bytes());
        var input = assertInstanceOf(CommandIntentInput.Submit.class, result.input()).request().input();
        assertThrows(UnsupportedOperationException.class, () -> input.content().add(MessageContent.text("changed")));
        assertThrows(UnsupportedOperationException.class, () -> input
            .metadata()
            .orElseThrow()
            .put("changed", "value"));
    }

    @Test
    void oneSelectedReaderCanBeReusedConcurrentlyWithoutCrossRequestState() throws Exception {
        var reader = SelectedCommandReader.forVersion(CommandReaderFixtures.VERSION);
        var pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<String>> jobs = new ArrayList<>();
            List<String> ids = CommandReaderFixtures.ids(CommandReaderFixtures.REQUESTS).subList(0, 24);
            for (String id : ids) {
                jobs.add(() -> reader
                    .read(CommandReaderFixtures.raw(CommandReaderFixtures.bytes(CommandReaderFixtures.REQUESTS,
                                    id + ".variant")), CommandReaderFixtures.context(id))
                    .canonicalIntent()
                    .digest());
            }
            List<String> expected = new ArrayList<>();
            for (String id : ids) {
                expected.add(CommandReaderFixtures.GOLDEN.getProperty(id + ".digest"));
            }
            for (String id : List.of("name-carrier-control-0000", "gap-then-invalid-deadline")) {
                expected.add(CommandReaderFixtures.REJECTIONS.getProperty(id + ".reason"));
                jobs.add(() -> assertThrows(CommandReadException.class, () -> reader.read(CommandReaderFixtures.raw(CommandReaderFixtures.bytes(CommandReaderFixtures.REJECTIONS,
                                id + ".body")), CommandReaderFixtures.baseContext("SUBMIT")))
                    .reason()
                    .name());
            }
            var results = pool.invokeAll(jobs);
            for (int i = 0; i < expected.size(); i++) {
                assertEquals(expected.get(i), results.get(i).get());
            }
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}
