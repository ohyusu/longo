package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.session.CommandKey;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandReply;
import io.github.ohyusu.longo.api.session.CreateSessionRequest;
import io.github.ohyusu.longo.api.session.ParentScopeRef;
import io.github.ohyusu.longo.api.session.ReadCut;
import io.github.ohyusu.longo.api.session.SessionHandle;
import io.github.ohyusu.longo.api.session.SessionSnapshot;
import io.github.ohyusu.longo.api.session.SnapshotPageRef;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalSnapshotPageAssociationTest {
    @Test
    void originalManifestReadsEveryCollectionWithoutExecutingWork() {
        try (Fixture fixture = new Fixture()) {
            SessionSnapshot original = fixture.handle.snapshot().toCompletableFuture().join();
            for (var collection : SnapshotPageRef.Collection.values()) {
                var reference = SnapshotPageRef.first(original, collection);
                var page = fixture.handle.snapshotPage(reference).toCompletableFuture().join();
                reference.requirePage(page);
                assertThat(reference.next(page)).isEmpty();
            }
        }
    }

    @Test
    void originalPageTokenCannotBeAssociatedWithAnotherRevision() {
        rejectChangedCut(cut -> ReadCut.of(cut.scope(), cut.revision() + 1, cut.viewRef(), cut.observedAt()));
    }

    @Test
    void originalPageTokenCannotBeAssociatedWithAnotherDisclosureView() {
        rejectChangedCut(cut -> ReadCut.of(cut.scope(), cut.revision(), "different-view", cut.observedAt()));
    }

    @Test
    void originalPageTokenCannotBeAssociatedWithAnotherObservationTime() {
        rejectChangedCut(cut -> ReadCut.of(cut.scope(), cut.revision(), cut.viewRef(), cut.observedAt().plusNanos(1000)));
    }

    @Test
    void originalCommandPageTokenCannotBeAssociatedWithTheTurnCollection() {
        try (Fixture fixture = new Fixture()) {
            SessionSnapshot original = fixture.handle.snapshot().toCompletableFuture().join();
            var mixedCollections = SessionSnapshot.Collections.of(original.collections().commands(),
                    original.collections().commands(), original.collections().interactions());
            SessionSnapshot mixed = copy(original, original.readCut(), mixedCollections);
            assertAssociationRejected(fixture.handle, SnapshotPageRef.first(mixed, SnapshotPageRef.Collection.TURNS));
        }
    }

    private static void rejectChangedCut(UnaryOperator<ReadCut> change) {
        try (Fixture fixture = new Fixture()) {
            SessionSnapshot original = fixture.handle.snapshot().toCompletableFuture().join();
            SessionSnapshot mixed = copy(original, change.apply(original.readCut()), original.collections());
            assertAssociationRejected(fixture.handle, SnapshotPageRef.first(mixed, SnapshotPageRef.Collection.COMMANDS));
            var originalReference = SnapshotPageRef.first(original, SnapshotPageRef.Collection.COMMANDS);
            originalReference.requirePage(fixture.handle.snapshotPage(originalReference).toCompletableFuture().join());
        }
    }

    private static SessionSnapshot copy(SessionSnapshot original, ReadCut cut, SessionSnapshot.Collections collections) {
        // The public value constructor is passive: the original token still authenticates the
        // retained page, while the typed handle must reject an inconsistent manifest association.
        return SessionSnapshot.of(original.snapshotRef(), original.sessionRef(), cut, original.lifecycle(),
                original.configRevision(), original.historyHead(), collections, original.tailCursor(), original.expiresAt());
    }

    private static void assertAssociationRejected(SessionHandle handle, SnapshotPageRef reference) {
        assertThatThrownBy(() -> handle.snapshotPage(reference).toCompletableFuture().join())
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicInteger modelCalls = new AtomicInteger();
        private final HarnessAgent harness;
        private final SessionHandle handle;

        Fixture() {
            Clock clock = Clock.fixed(Instant.parse("2026-11-18T00:00:00Z"), ZoneOffset.UTC);
            AgentModel model = new AgentModel() {
                @Override public String id() { return "snapshot-association-model"; }
                @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> events) {
                    modelCalls.incrementAndGet();
                    throw new AssertionError("Passive snapshot reads must not dispatch a model");
                }
            };
            Agent definition = Agent.builder().id("snapshot-association").instructions("Observe")
                    .model(model).build();
            harness = HarnessAgent.of(definition, AgentHarness.builder().clock(clock).build(),
                    AgentRunnerOptions.builder().clock(clock).build());
            var access = harness.sessionAccess();
            ParentScopeRef parent = ParentScopeRef.of(access.creationScope().toCompletableFuture().join().scope());
            var reply = access.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("create"))
                    .toCompletableFuture().join();
            assertThat(reply).isInstanceOf(CommandReply.Accepted.class);
            var accepted = (CommandReply.Accepted<CommandReceipt.SessionCreated>) reply;
            handle = access.session(accepted.result().sessionRef());
        }

        @Override public void close() {
            try { assertThat(modelCalls).hasValue(0); }
            finally { handle.close(); harness.close(); }
        }
    }
}
