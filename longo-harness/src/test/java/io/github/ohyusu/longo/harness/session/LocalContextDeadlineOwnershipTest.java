package io.github.ohyusu.longo.harness.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import io.github.ohyusu.longo.api.session.ContextWorkResponse;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.context.ContextRetrievalBinding;
import io.github.ohyusu.longo.harness.context.ContextRetrievedDocument;
import java.lang.ref.WeakReference;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class LocalContextDeadlineOwnershipTest {
    enum Completion { SUCCEEDED, FAILED, CANCELLED, OWNER_CLOSED }

    @ParameterizedTest
    @EnumSource(Completion.class)
    void completedContextCannotRetainClosedSessionUntilItsOriginalDeadline(Completion completion) throws Exception {
        WeakReference<AgentSession> session = completedOwner(completion);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!session.refersTo(null) && System.nanoTime() < until) {
            System.gc();
            Thread.sleep(10);
        }
        assertTrue(session.refersTo(null), "A completed deadline notification must not retain its closed Session");
    }

    @Test
    void pendingRetrievalStillSettlesAtItsOriginalDeadline() throws Exception {
        try (var fixture = new Fixture()) {
            Instant deadline = fixture.clock.instant().plusMillis(100);
            var receipt = fixture.prepare(Optional.of(deadline));
            fixture.clock.at = deadline;
            var observed = fixture.await(receipt.commandRef(), ContextWorkResponse.Execution.FAILED);
            assertEquals("context.deadline", observed.failureCode().orElseThrow());
            fixture.documents.complete(List.of(new ContextRetrievedDocument(
                    "late", "v1", "late result", Optional.empty())));
            assertEquals(ContextWorkResponse.Execution.FAILED,
                    fixture.session.contextWork.observe(receipt.commandRef()).execution());
        }
    }

    private static WeakReference<AgentSession> completedOwner(Completion completion) throws Exception {
        try (var fixture = new Fixture()) {
            var receipt = fixture.prepare(Optional.empty());
            switch (completion) {
                case SUCCEEDED -> {
                    fixture.documents.complete(List.of(new ContextRetrievedDocument(
                            "document", "v1", "original fact", Optional.empty())));
                    fixture.await(receipt.commandRef(), ContextWorkResponse.Execution.SUCCEEDED);
                }
                case FAILED -> {
                    fixture.documents.completeExceptionally(new IllegalStateException("Source unavailable"));
                    fixture.await(receipt.commandRef(), ContextWorkResponse.Execution.FAILED);
                }
                case CANCELLED -> {
                    fixture.session.contextWork.cancel(receipt.commandRef(), "cancel", fixture.session.actor, () -> {});
                    fixture.await(receipt.commandRef(), ContextWorkResponse.Execution.CANCELLED);
                }
                case OWNER_CLOSED -> {
                    fixture.session.close();
                    fixture.await(receipt.commandRef(), ContextWorkResponse.Execution.CANCELLED);
                }
            }
            return new WeakReference<>(fixture.session);
        }
    }

    private static final class MutableClock extends Clock {
        volatile Instant at = Instant.parse("2026-11-18T00:00:00Z");
        @Override public Instant instant() { return at; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    private static final class Fixture implements AutoCloseable {
        final MutableClock clock = new MutableClock();
        final CompletableFuture<ModelResponse> foreground = new CompletableFuture<>();
        final CompletableFuture<List<ContextRetrievedDocument>> documents = new CompletableFuture<>();
        final CountDownLatch providerEntered = new CountDownLatch(1);
        final CountDownLatch sourceEntered = new CountDownLatch(1);
        final AgentSession session;

        Fixture() {
            AgentModel model = new AgentModel() {
                @Override public String id() { return "context-deadline-ownership"; }
                @Override public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
                @Override public CompletionStage<ModelResponse> generate(
                        ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> events) {
                    providerEntered.countDown();
                    return foreground;
                }
            };
            var source = new ContextRetrievalBinding("source", "v1", query -> true, query -> {
                sourceEntered.countDown();
                return documents;
            }, (query, document) -> true, (query, document) -> 1);
            var options = ContextOptions.of(List.of(), List.of(
                    new ContextOptions.RetrievalPolicy("retrieval", "v1", List.of(source), policy -> true)));
            var agent = Agent.builder().id("context-deadline").instructions("Answer").model(model).build();
            session = new AgentSession(agent, AgentHarness.builder().clock(clock).build(),
                    AgentRunnerOptions.builder().clock(clock).maxConcurrentRuns(1).build(), 2);
            session.contextWork = new LocalContextOperations(session, options);
            session.profile = EffectiveProfile.withContextOperations(session.profile, options.limits());
            session.initializeMemory();
        }

        io.github.ohyusu.longo.api.session.CommandReceipt prepare(Optional<Instant> deadline) throws Exception {
            var submitted = session.submit("original input", "submit");
            assertTrue(providerEntered.await(5, TimeUnit.SECONDS));
            var request = new ContextPreparationRequest.Retrieval(
                    TurnRef.of(session.publicRef, submitted.targetTurn().orElseThrow().turnId()), 0, session.historyHead,
                    "retrieval", deadline, "facts", 1);
            var receipt = session.contextWork.prepare(request, "prepare", session.actor, () -> {}, () -> {}, () -> {});
            assertTrue(sourceEntered.await(5, TimeUnit.SECONDS));
            // The one boundary worker must have installed completion forwarding before this barrier.
            session.contextBoundary(() -> CompletableFuture.completedFuture(null))
                    .stage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            return receipt;
        }

        ContextWorkResponse await(io.github.ohyusu.longo.api.session.CommandRef preparation,
                ContextWorkResponse.Execution execution) throws Exception {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            ContextWorkResponse observed;
            do {
                observed = session.contextWork.observe(preparation);
                if (observed.execution() == execution) return observed;
                Thread.sleep(5);
            } while (System.nanoTime() < until);
            assertEquals(execution, observed.execution());
            return observed;
        }

        @Override public void close() {
            try {
                session.close();
            } finally {
                foreground.complete(ModelResponse.completed(
                        AgentMessage.assistant(MessageId.of("cleanup"), "done", List.of())));
                documents.complete(List.of());
            }
        }
    }
}
