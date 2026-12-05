package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import java.util.LinkedHashMap;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.session.CommandKey;
import io.github.ohyusu.longo.api.session.CommandLookup;
import io.github.ohyusu.longo.api.session.CommandLookupRef;
import io.github.ohyusu.longo.api.session.CommandReply;
import io.github.ohyusu.longo.api.session.CreateSessionRequest;
import io.github.ohyusu.longo.api.session.EventCursor;
import io.github.ohyusu.longo.api.session.EffectCursor;
import io.github.ohyusu.longo.api.session.EffectObservation;
import io.github.ohyusu.longo.api.session.OutputCursor;
import io.github.ohyusu.longo.api.session.OutputRef;
import io.github.ohyusu.longo.api.session.PageReadLimits;
import io.github.ohyusu.longo.api.session.ParentScopeRef;
import io.github.ohyusu.longo.api.session.ReadFailure;
import io.github.ohyusu.longo.api.session.SessionHandle;
import io.github.ohyusu.longo.api.session.SnapshotPage;
import io.github.ohyusu.longo.api.session.SnapshotPageRef;
import io.github.ohyusu.longo.api.session.SubmitRequest;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class LocalObservationBoundaryTest {
    private static final PageReadLimits PAGE = PageReadLimits.maximum();

    @Test
    void eventTokenCannotBeReboundToAnotherSessionEvenAtTheSameSequence() throws Exception {
        try (Fixture f = new Fixture()) {
            Owned first = f.create("events-first");
            Owned second = f.create("events-second");
            var firstSnapshot = await(first.handle.snapshot());
            var secondSnapshot = await(second.handle.snapshot());
            assertThat(first.handle.ref().scope()).isNotEqualTo(second.handle.ref().scope());

            f.run(first, "first", "first-key");
            f.run(second, "second", "second-key");
            assertThat(await(first.handle.events(EventCursor.after(firstSnapshot), PAGE)).events()).isNotEmpty();
            assertThat(await(second.handle.events(EventCursor.after(secondSnapshot), PAGE)).events()).isNotEmpty();

            // The HTTP-facing seam receives the caller's path and raw token separately. A typed
            // cursor's client-side Session check alone cannot protect this authority boundary.
            failure(f.access.events(second.handle.ref(), firstSnapshot.tailCursor(), PAGE), "INVALID_CURSOR");
            failure(f.access.events(first.handle.ref(), secondSnapshot.tailCursor(), PAGE), "INVALID_CURSOR");
            failure(second.handle.events(EventCursor.after(firstSnapshot), PAGE), "INVALID_CURSOR");
            f.counts(4, 2);
        }
    }

    @Test
    void fixedSnapshotAndOutputPagesKeepTheirOriginalBytesAfterNewWork() throws Exception {
        try (Fixture f = new Fixture()) {
            Owned session = f.create("fixed-cut");
            var first = f.run(session, "original", "original-key");
            var turn = await(session.handle.turn(first.result().turnRef()));
            var outputCursor = OutputCursor.first(turn);
            var originalOutputs = await(session.handle.outputs(outputCursor, PAGE));
            assertThat(originalOutputs.items()).anyMatch(item -> item.kind() == OutputRef.Kind.TOOL_RESULT);
            byte[] outputBytes = SessionObservationCodec.encode(originalOutputs).bytes();
            var originalSnapshot = await(session.handle.snapshot());
            var turnsCursor = SnapshotPageRef.first(originalSnapshot, SnapshotPageRef.Collection.TURNS);
            var commandsCursor = SnapshotPageRef.first(originalSnapshot, SnapshotPageRef.Collection.COMMANDS);
            byte[] turnPage = SessionObservationCodec.encode(await(session.handle.snapshotPage(turnsCursor))).bytes();
            byte[] commandPage = SessionObservationCodec.encode(await(session.handle.snapshotPage(commandsCursor))).bytes();
            List<byte[]> content = new ArrayList<>();
            for (var item : originalOutputs.items()) {
                content.add(await(f.access.readContent(session.handle.ref().scope(), item.contentRef())));
            }

            var second = f.run(session, "new work", "new-key");
            var current = await(session.handle.snapshot());
            assertThat(current.readCut().revision()).isGreaterThan(originalSnapshot.readCut().revision());
            assertThat(current.collections().turns().count()).isEqualTo(2);
            var currentTurns = (SnapshotPage.Turns) await(session.handle.snapshotPage(
                    SnapshotPageRef.first(current, SnapshotPageRef.Collection.TURNS)));
            assertThat(currentTurns.items()).extracting(value -> value.turnRef())
                    .containsExactly(first.result().turnRef(), second.result().turnRef());

            assertThat(SessionObservationCodec.encode(await(session.handle.outputs(outputCursor, PAGE))).bytes())
                    .containsExactly(outputBytes);
            assertThat(SessionObservationCodec.encode(await(session.handle.snapshotPage(turnsCursor))).bytes())
                    .containsExactly(turnPage);
            assertThat(SessionObservationCodec.encode(await(session.handle.snapshotPage(commandsCursor))).bytes())
                    .containsExactly(commandPage);
            for (int i = 0; i < originalOutputs.items().size(); i++) {
                assertThat(await(f.access.readContent(session.handle.ref().scope(), originalOutputs.items().get(i).contentRef())))
                        .containsExactly(content.get(i));
            }
            f.counts(4, 2);
        }
    }

    @Test
    void capacityFailureDoesNotPublishAnUnreturnedCutOrReexecuteBusinessWork() throws Exception {
        try (Fixture f = new Fixture()) {
            Owned session = f.create("capacity-original");
            var first = f.run(session, "visible", "visible-key");
            var originalTurn = await(session.handle.turn(first.result().turnRef()));
            var originalCursor = OutputCursor.first(originalTurn);
            byte[] originalPage = SessionObservationCodec.encode(await(session.handle.outputs(originalCursor, PAGE))).bytes();
            var originalSnapshot = await(session.handle.snapshot());
            var originalCommands = SnapshotPageRef.first(originalSnapshot, SnapshotPageRef.Collection.COMMANDS);
            byte[] commandPage = SessionObservationCodec.encode(await(session.handle.snapshotPage(originalCommands))).bytes();
            long limit = first.receipt().effectiveProfile().value().limits().observation().maxConcurrentSnapshotsPerOwner();
            assertThat(limit).isBetween(1L, 32L);
            // One original cut already exists. Other Sessions consume the same advertised owner
            // budget without invoking a provider or manufacturing journal/projection state.
            for (long i = 1; i < limit; i++) {
                await(f.create("capacity-filler-" + i).handle.snapshot());
            }
            f.counts(2, 1);

            var second = f.run(session, "unpublished", "unpublished-key");
            f.counts(4, 2);
            failure(session.handle.snapshot(), "OBSERVATION_CAPACITY");
            var neverReturned = PublicContentCodec.messagePayload(List.of(MessageContent.text("answer:unpublished")));
            failure(f.access.readContent(session.handle.ref().scope(), neverReturned.digest()), "NOT_FOUND");
            assertThat(SessionObservationCodec.encode(await(session.handle.outputs(originalCursor, PAGE))).bytes())
                    .containsExactly(originalPage);
            assertThat(SessionObservationCodec.encode(await(session.handle.snapshotPage(originalCommands))).bytes())
                    .containsExactly(commandPage);
            // Ordinary fixed Turn collections do not allocate an explicit Session snapshot slot.
            var secondTurn = await(session.handle.turn(second.result().turnRef()));
            assertThat(await(session.handle.outputs(OutputCursor.first(secondTurn), PAGE)).items()).isNotEmpty();
            assertThat(await(f.access.readContent(session.handle.ref().scope(), neverReturned.digest())))
                    .containsExactly(neverReturned.bytes());
            var lookup = await(session.handle.command(CommandKey.of("unpublished-key")));
            assertThat(lookup.status()).isEqualTo(CommandLookup.Status.FOUND);
            assertThat(lookup.commandView().orElseThrow().receipt()).isEqualTo(second.receipt());
            f.counts(4, 2);
        }
    }

    @Test
    void actualCursorExpiryPreservesOriginalBusinessKeysWithoutAnotherExecution() throws Exception {
        try (Fixture f = new Fixture()) {
            Owned session = f.create("expiry-create");
            var original = f.run(session, "expires", "expiry-submit");
            var turn = await(session.handle.turn(original.result().turnRef()));
            var cursor = OutputCursor.first(turn);
            assertThat(await(session.handle.outputs(cursor, PAGE)).items()).isNotEmpty();
            var snapshot = await(session.handle.snapshot());
            var page = SnapshotPageRef.first(snapshot, SnapshotPageRef.Collection.TURNS);
            byte[] originalReceipt = CommandReceiptCodec.encode(original.receipt()).bytes();
            assertThat(snapshot.expiresAt()).isAfter(f.clock.instant());

            f.clock.at(snapshot.expiresAt());
            failure(session.handle.outputs(cursor, PAGE), "CURSOR_EXPIRED");
            failure(session.handle.snapshotPage(page), "CURSOR_EXPIRED");
            var command = await(session.handle.command(CommandKey.of("expiry-submit")));
            assertThat(command.status()).isEqualTo(CommandLookup.Status.FOUND);
            assertThat(CommandReceiptCodec.encode(command.commandView().orElseThrow().receipt()).bytes())
                    .containsExactly(originalReceipt);
            var replay = accepted(await(session.handle.submit(SubmitRequest.text("expires"), CommandKey.of("expiry-submit"))));
            assertThat(CommandReceiptCodec.encode(replay.receipt()).bytes()).containsExactly(originalReceipt);
            var createLookup = await(f.access.creationCommand(CommandLookupRef.of(session.parent.value(), CommandKey.of("expiry-create"))));
            assertThat(createLookup.commandView().orElseThrow().receipt()).isEqualTo(session.created.receipt());
            var createReplay = accepted(await(f.access.createSession(session.parent, CreateSessionRequest.defaults(), CommandKey.of("expiry-create"))));
            assertThat(createReplay.receipt()).isEqualTo(session.created.receipt());
            assertThat(f.opened).hasSize(1);
            f.counts(2, 1);

            var renewed = await(session.handle.snapshot());
            assertThat(renewed.snapshotRef()).isNotEqualTo(snapshot.snapshotRef());
            assertThat(renewed.readCut().revision()).isEqualTo(snapshot.readCut().revision());
            assertThat(renewed.historyHead()).isEqualTo(snapshot.historyHead());
            assertThat(renewed.collections().turns().count()).isEqualTo(1);
            assertThat(renewed.expiresAt()).isAfter(f.clock.instant());
            f.counts(2, 1);
        }
    }

    @Test
    void fortyRealTurnsAndMultipleObserversDoNotAllocateSnapshotSlotsOrPollRoots() throws Exception {
        try (Fixture f = new Fixture()) {
            Owned a = f.create("continuous-a"), b = f.create("continuous-b");
            var first = f.run(a, "first", "continuous-first");
            var original = await(a.handle.turn(first.result().turnRef()));
            var originalCursor = OutputCursor.first(original);
            byte[] originalPage = SessionObservationCodec.encode(await(a.handle.outputs(originalCursor, PAGE))).bytes();
            long firstRevision = original.readCut().revision();
            for (int index = 1; index < 40; index++) {
                Owned current = index % 2 == 0 ? a : b;
                var accepted = f.run(current, "value-" + index, "continuous-" + index);
                var observation = await(current.handle.turn(accepted.result().turnRef()));
                assertThat(OutputCursor.first(observation).token()).hasSize(220);
                assertThat(EffectCursor.first(observation).token()).hasSize(220);
                LocalSessionViews.RetentionCounts retained = current.original.views.retentionCounts();
                // Three borrowed observers use exactly the same authority, Session and retained prefix.
                for (int observer = 0; observer < 3; observer++) {
                    try (SessionHandle borrowed = f.access.session(current.handle.ref())) {
                        for (int poll = 0; poll < 10; poll++) {
                            var repeated = await(borrowed.turn(accepted.result().turnRef()));
                            await(borrowed.outputs(OutputCursor.first(repeated), PAGE));
                            await(borrowed.effects(EffectCursor.first(repeated), PAGE));
                        }
                    }
                }
                assertThat(current.original.views.retentionCounts()).isEqualTo(retained);
                assertThat(retained.snapshots()).isZero();
                assertThat(retained.cachedPages()).isZero();
            }
            assertThat(a.original.revision - firstRevision).isGreaterThanOrEqualTo(40);
            assertThat(b.original.revision).isGreaterThanOrEqualTo(40);
            assertThat(SessionObservationCodec.encode(await(a.handle.outputs(originalCursor, PAGE))).bytes())
                    .containsExactly(originalPage);
            f.counts(80, 40);
        }
    }

    @Test
    void originalUnknownPrefixDoesNotBecomeAppliedAfterResultAndControlProgress() throws Exception {
        try (Fixture f = new Fixture(true)) {
            Owned session = f.create("unknown-prefix");
            var accepted = accepted(await(session.handle.submit(SubmitRequest.text("held"), CommandKey.of("held-submit"))));
            assertThat(f.toolEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var original = await(session.handle.turn(accepted.result().turnRef()));
            var originalEffects = EffectCursor.first(original);
            var unknown = await(session.handle.effects(originalEffects, PAGE));
            assertThat(unknown.items()).hasSize(1);
            assertThat(unknown.items().get(0).effectKnowledge()).isEqualTo(EffectObservation.EffectKnowledge.UNKNOWN);
            byte[] oldEffects = SessionObservationCodec.encode(unknown).bytes();
            var originalOutputs = OutputCursor.first(original);
            byte[] oldOutputs = SessionObservationCodec.encode(await(session.handle.outputs(originalOutputs, PAGE))).bytes();
            String evidence = unknown.items().get(0).evidenceRefs().get(0);
            byte[] oldEvidence = await(f.access.readContent(session.handle.ref().scope(), evidence));

            f.toolResult.complete(ToolResult.success("actual-tool-result"));
            assertThat(await(session.original.completion(accepted.result().turnRef().turnId())).status()).isEqualTo(TurnStatus.SUCCEEDED);
            var latest = await(session.handle.turn(accepted.result().turnRef()));
            assertThat(await(session.handle.effects(EffectCursor.first(latest), PAGE)).items().get(0).effectKnowledge())
                    .isEqualTo(EffectObservation.EffectKnowledge.APPLIED);
            accepted(await(session.handle.closeNewWork(CommandKey.of("closed-after-result"))));
            assertThat(SessionObservationCodec.encode(await(session.handle.effects(originalEffects, PAGE))).bytes()).containsExactly(oldEffects);
            assertThat(SessionObservationCodec.encode(await(session.handle.outputs(originalOutputs, PAGE))).bytes()).containsExactly(oldOutputs);
            assertThat(await(f.access.readContent(session.handle.ref().scope(), evidence))).containsExactly(oldEvidence);
            f.counts(2, 1);
        }
    }

    @Test
    void ordinaryCollectionAuthenticatesTargetFamilyExpiryAndCurrentReadAuthority() throws Exception {
        try (Fixture f = new Fixture()) {
            Owned a = f.create("auth-a"), b = f.create("auth-b");
            var first = f.run(a, "first", "first");
            var second = f.run(a, "second", "second");
            var other = f.run(b, "other", "other");
            var observed = await(a.handle.turn(first.result().turnRef()));
            String output = OutputCursor.first(observed).token();
            String effect = EffectCursor.first(observed).token();
            assertThat(output).hasSize(220);
            failure(f.access.outputs(second.result().turnRef(), output, PAGE), "INVALID_CURSOR");
            failure(f.access.outputs(other.result().turnRef(), output, PAGE), "INVALID_CURSOR");
            failure(f.access.effects(first.result().turnRef(), output, PAGE), "INVALID_CURSOR");
            failure(f.access.outputs(first.result().turnRef(), effect, PAGE), "INVALID_CURSOR");
            String tampered = output.substring(0, 20) + (output.charAt(20) == 'A' ? 'B' : 'A') + output.substring(21);
            failure(f.access.outputs(first.result().turnRef(), tampered, PAGE), "INVALID_CURSOR");
            f.readAllowed.set(false);
            failure(f.access.outputs(first.result().turnRef(), output, PAGE), "FORBIDDEN");
            failure(f.access.outputs(first.result().turnRef(), tampered, PAGE), "FORBIDDEN");
            f.clock.at(observed.readCut().observedAt().plusSeconds(300));
            failure(f.access.outputs(first.result().turnRef(), output, PAGE), "FORBIDDEN");
            f.readAllowed.set(true);
            failure(f.access.outputs(first.result().turnRef(), output, PAGE), "CURSOR_EXPIRED");
            assertThat(await(a.handle.command(CommandKey.of("first"))).status()).isEqualTo(CommandLookup.Status.FOUND);
            f.counts(6, 3);
        }
    }

    @Test
    void missingOriginalProvenanceCannotBeRepairedFromCurrentStepOrCurrentResult() throws Exception {
        try (Fixture f = new Fixture()) {
            Owned session = f.create("source-integrity");
            var accepted = f.run(session, "source", "source");
            var original = await(session.handle.turn(accepted.result().turnRef()));
            var cursor = EffectCursor.first(original);
            var old = await(session.handle.effects(cursor, PAGE));
            assertThat(old.items()).hasSize(1);
            // Component corruption oracle: remove the retained proposal fact, without replacing
            // the original runtime, journal or successful result with a synthetic authority.
            AgentSession.TurnEntry turn = session.original.turns.get(accepted.result().turnRef().turnId());
            var source = new LinkedHashMap<>(turn.toolSources);
            synchronized (session.original.lock) { turn.toolSources.clear(); }
            failure(session.handle.effects(cursor, PAGE), "OBSERVATION_UNAVAILABLE");
            synchronized (session.original.lock) { turn.toolSources.putAll(source); }
            assertThat(await(session.handle.effects(cursor, PAGE))).isEqualTo(old);
            f.counts(2, 1);
        }
    }

    private record Owned(AgentSession original, SessionHandle handle, ParentScopeRef parent,
            CommandReply.Accepted<CommandReceipt.SessionCreated> created) {}

    private static final class Fixture implements AutoCloseable {
        final MutableClock clock = new MutableClock();
        final AtomicInteger models = new AtomicInteger(), tools = new AtomicInteger(), ids = new AtomicInteger();
        final List<AgentSession> opened = new ArrayList<>();
        final AtomicBoolean readAllowed = new AtomicBoolean(true);
        final CountDownLatch toolEntered = new CountDownLatch(1);
        final CompletableFuture<ToolResult> toolResult = new CompletableFuture<>();
        final HarnessAgent harness;
        final LocalSessionAccess.Owner owner;
        final LocalSessionAccess access;

        Fixture() { this(false); }
        Fixture(boolean gateTool) {
            AgentModel model = new AgentModel() {
                @Override public String id() { return "local-observation-model"; }
                @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> events) {
                    models.incrementAndGet();
                    var messages = request.messages();
                    var last = messages.get(messages.size() - 1);
                    if (last.role() == MessageRole.USER) {
                        return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(
                                messageId(), "", List.of(new ToolCall(ToolCallId.of("call_" + ids.incrementAndGet()), "lookup", "{}")))));
                    }
                    assertThat(last.role()).isEqualTo(MessageRole.TOOL);
                    String input = messages.stream().filter(value -> value.role() == MessageRole.USER)
                            .reduce((previous, next) -> next).orElseThrow().requireTextOnly();
                    return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(
                            messageId(), "answer:" + input, List.of())));
                }
            };
            Tool tool = new Tool(ToolSpec.builder("lookup").description("Read one controlled observation")
                    .inputSchema("{\"type\":\"object\"}").build(), EffectKind.READ_ONLY, Duration.ofSeconds(30),
                    (invocation, context) -> {
                        tools.incrementAndGet(); toolEntered.countDown();
                        return gateTool ? toolResult : CompletableFuture.completedFuture(ToolResult.success("actual-tool-result"));
                    });
            Agent definition = Agent.builder().id("local-observation-boundary").instructions("Read, then answer")
                    .model(model).tool(tool).build();
            harness = HarnessAgent.of(definition, AgentHarness.builder().clock(clock).build(),
                    AgentRunnerOptions.builder().clock(clock).build());
            // The real owner's factory captures only a test completion handle. Admission, command
            // identity, dispatch, journals and all observed pages remain the production authorities.
            owner = new LocalSessionAccess.Owner(maxTurns -> {
                AgentSession original = harness.openSession(maxTurns);
                opened.add(original);
                return original;
            }, clock);
            access = owner.access(new CommandIntentInput.IntentActor(
                    "test", "owner", CommandIntentInput.ActorKind.SERVICE),
                    "test-owner-binding", permission -> permission != LocalSessionAccess.Permission.READ || readAllowed.get());
        }

        MessageId messageId() { return MessageId.of("message_" + ids.incrementAndGet()); }
        Owned create(String key) throws Exception {
            ParentScopeRef parent = ParentScopeRef.of(await(access.creationScope()).scope());
            var created = accepted(await(access.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of(key))));
            return new Owned(opened.get(opened.size() - 1), access.session(created.result().sessionRef()), parent, created);
        }
        CommandReply.Accepted<CommandReceipt.TurnAccepted> run(
                Owned session, String text, String key) throws Exception {
            var accepted = accepted(await(session.handle.submit(SubmitRequest.text(text), CommandKey.of(key))));
            var terminal = await(session.original.completion(accepted.result().turnRef().turnId()));
            assertThat(terminal.status()).isEqualTo(TurnStatus.SUCCEEDED);
            return accepted;
        }
        void counts(int modelCalls, int toolCalls) {
            assertThat(models).hasValue(modelCalls);
            assertThat(tools).hasValue(toolCalls);
        }
        @Override public void close() { toolResult.complete(ToolResult.success("actual-tool-result")); owner.end(); harness.close(); }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-26T00:00:00Z"));
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) {
            if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException("UTC-only test clock");
            return this;
        }
        @Override public Instant instant() { return now.get(); }
        void at(Instant value) {
            assertThat(value).isAfterOrEqualTo(now.get());
            now.set(value);
        }
    }

    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(
            CommandReply<R> reply) {
        assertThat(reply).isInstanceOf(CommandReply.Accepted.class);
        return (CommandReply.Accepted<R>) reply;
    }
    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
    private static void failure(CompletionStage<?> stage, String code) throws Exception {
        try {
            await(stage);
            throw new AssertionError("Expected passive observation failure " + code);
        } catch (ExecutionException failed) {
            assertThat(failed.getCause()).isInstanceOf(ReadFailure.class);
            var failure = (ReadFailure) failed.getCause();
            assertThat(failure.errorDeclaration()).isPresent();
            assertThat(failure.errorDeclaration().orElseThrow().code()).isEqualTo(code);
        }
    }
}
