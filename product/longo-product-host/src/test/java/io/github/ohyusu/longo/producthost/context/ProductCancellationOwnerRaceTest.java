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
import io.github.ohyusu.longo.producthost.provider.ProductProviderRetryingModel;
import io.github.ohyusu.longo.producthost.provider.ProductProviderRetryPolicy;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetry;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetryModel;
import io.github.ohyusu.longo.producthost.provider.ProductProviderUsageNormalizer;
import io.github.ohyusu.longo.producthost.session.ProductConversationCompactionState;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class ProductCancellationOwnerRaceTest {
    @Test
    void retryHasOneCancellationOwnerUntilItsSourceCleanupFinishes() throws Exception {
        assertSingleOwner(source -> generate(new ProductProviderRetryingModel(model(source),
                new ProductProviderRetryPolicy(1, Duration.ofMillis(1), Duration.ofMillis(1), Set.of()),
                new ProductProviderTelemetry())));
    }

    @Test
    void telemetryHasOneCancellationOwnerUntilItsSourceCleanupFinishes() throws Exception {
        assertSingleOwner(source -> generate(new ProductProviderTelemetryModel(model(source),
                ProductProviderUsageNormalizer.totalsOnly(), new ProductProviderTelemetry())));
    }

    @Test
    void compactionHasOneCancellationOwnerUntilItsSourceCleanupFinishes() throws Exception {
        var owner = new AtomicReference<ConversationCompactionProjector>();
        try {
            assertSingleOwner(source -> {
                var projector = new ConversationCompactionProjector(1_000, 500, 200, model(source),
                        RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision),
                        ignored -> {});
                owner.set(projector);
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
                return projector.project(canonical, context).toCompletableFuture();
            });
        } finally {
            if (owner.get() != null) {
                owner.get().close();
            }
        }
    }

    private static void assertSingleOwner(
            Function<CompletableFuture<ModelResponse>, CompletableFuture<?>> start) throws Exception {
        var source = new HeldCancellation();
        CompletableFuture<?> result = start.apply(source);
        var callbacks = new AtomicInteger();
        result.whenComplete((value, failure) -> callbacks.incrementAndGet());
        var first = new FutureTask<>(() -> result.cancel(false));
        Thread caller = new Thread(first, "product-first-cancellation");
        try {
            caller.start();
            assertThat(source.entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(source.isCancelled()).isFalse();
            boolean second = result.cancel(true);
            assertThat(callbacks.get()).as("No consumer delivery ahead of the owned cleanup").isZero();
            assertThat(second).as("A pending cancellation has one owner").isFalse();
            assertThat(result.isDone()).isFalse();
        } finally {
            source.release.countDown();
            caller.join(3_000);
        }
        assertThat(caller.isAlive()).isFalse();
        assertThat(first.get(2, TimeUnit.SECONDS)).isTrue();
        assertThat(source.isCancelled()).isTrue();
        assertThat(source.interrupt.get()).isEqualTo(false);
        assertThat(result.isCancelled()).isTrue();
        assertThat(result.cancel(true)).as("Repeated cancellation after delivery retains CF semantics").isTrue();
        assertThat(callbacks.get()).isEqualTo(1);
        assertThat(source.attempts.get()).isEqualTo(1);
    }

    private static CompletableFuture<ModelResponse> generate(AgentModel model) {
        var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "fixture")), List.of(), Map.of());
        var context = new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(30), () -> false);
        return model.generate(request, context, ignored -> {}).toCompletableFuture();
    }

    private static AgentModel model(CompletableFuture<ModelResponse> source) {
        return new AgentModel() {
            public String id() {
                return "cancellation-owner-fixture";
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                return source;
            }
        };
    }

    private static final class HeldCancellation extends CompletableFuture<ModelResponse> {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger attempts = new AtomicInteger();
        private final AtomicReference<Boolean> interrupt = new AtomicReference<>();

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            if (attempts.incrementAndGet() > 1) {
                return false;
            }
            interrupt.set(mayInterruptIfRunning);
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Owned cancellation was not released");
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
            return super.cancel(mayInterruptIfRunning);
        }
    }
}
