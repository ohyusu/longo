package io.github.ohyusu.longo.producthost.context;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.producthost.session.ProductConversationCompactionState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class ConversationCompactionCancellationOwnershipTest {
    @Test
    void cancellationReleasesTheProviderBeforeConsumerCallbacks() throws Exception {
        for (boolean interrupt : new boolean[] {false, true}) {
            var observedInterrupt = new AtomicReference<Boolean>();
            var source = new CompletableFuture<ModelResponse>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    observedInterrupt.set(mayInterruptIfRunning);
                    return super.cancel(mayInterruptIfRunning);
                }
            };
            try (Fixture fixture = project(source)) {
                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var callbackFailure = new AtomicReference<Throwable>();
                var cancellationFailure = new AtomicReference<Throwable>();
                var accepted = new AtomicReference<Boolean>();
                fixture.result().whenComplete((value, failure) -> {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("Consumer callback was not released");
                        }
                    } catch (Throwable callbackError) {
                        callbackFailure.set(callbackError);
                        if (callbackError instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
                Thread caller = new Thread(() -> {
                    try {
                        accepted.set(fixture.result().cancel(interrupt));
                    } catch (Throwable failure) {
                        cancellationFailure.set(failure);
                    }
                }, "compaction-consumer-cancel");
                try {
                    caller.start();
                    assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                    assertThat(source.isCancelled()).as("Owned source before consumer callback returns").isTrue();
                    assertThat(observedInterrupt.get()).isEqualTo(interrupt);
                } finally {
                    release.countDown();
                    caller.join(3_000);
                }
                assertThat(caller.isAlive()).isFalse();
                assertThat(callbackFailure.get()).isNull();
                assertThat(cancellationFailure.get()).isNull();
                assertThat(accepted.get()).isTrue();
                assertThat(fixture.store().load()).isEmpty();
            }
        }
    }

    @Test
    void aSynchronousSourceFailureCannotReplaceAcceptedCancellation() {
        var source = new CompletableFuture<ModelResponse>() {
            @Override
            public boolean cancel(boolean interrupt) {
                completeExceptionally(new IllegalStateException("Source settled during cancellation"));
                return false;
            }
        };
        try (Fixture fixture = project(source)) {
            assertThat(fixture.result().cancel(true)).isTrue();
            assertThat(fixture.result().isCancelled()).isTrue();
            assertThat(source.isCompletedExceptionally()).isTrue();
            assertThat(fixture.store().load()).isEmpty();
        }
    }

    @Test
    void aCompletedProjectionKeepsItsResultAndDoesNotCancelTheProvider() throws Exception {
        var cancellations = new AtomicInteger();
        var source = new CompletableFuture<ModelResponse>() {
            @Override
            public boolean cancel(boolean interrupt) {
                cancellations.incrementAndGet();
                return super.cancel(interrupt);
            }
        };
        try (Fixture fixture = project(source)) {
            source.complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("summary"), "Keep the current task and next step.", List.of())));
            List<AgentMessage> result = fixture.result().get(2, TimeUnit.SECONDS);
            assertThat(fixture.store().load()).isPresent();
            assertThat(fixture.result().cancel(true)).isFalse();
            assertThat(fixture.result().join()).isSameAs(result);
            assertThat(cancellations.get()).isZero();
        }
    }

    private static Fixture project(CompletableFuture<ModelResponse> source) {
        AgentModel model = new AgentModel() {
            public String id() {
                return "compaction-cancellation-fixture";
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                return source;
            }
        };
        var store = RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision);
        var projector = new ConversationCompactionProjector(1_000, 500, 200, model, store, ignored -> {});
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system"));
        for (int turn = 0; turn < 8; turn++) {
            messages.add(AgentMessage.user(MessageId.of("user-" + turn), "u".repeat(320)));
            messages.add(AgentMessage.assistant(MessageId.of("assistant-" + turn), "a".repeat(320), List.of()));
        }
        List<AgentMessage> canonical = List.copyOf(messages);
        var context = HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(30))
            .conversation(canonical)
            .build();
        return new Fixture(projector, projector.project(canonical, context).toCompletableFuture(), store);
    }

    private record Fixture(ConversationCompactionProjector projector, CompletableFuture<List<AgentMessage>> result,
            RevisionedProjectionStateStore<ProductConversationCompactionState> store) implements AutoCloseable {
        @Override
        public void close() {
            projector.close();
        }
    }
}
