package io.github.ohyusu.longo.producthost.context;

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
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.assertThat;

class ConversationCompactionPublicationTest {
    enum Settlement { CANCEL_PROJECTION, CLOSE_OWNER, COMPLETE }

    @ParameterizedTest
    @EnumSource(Settlement.class)
    void publicationHonorsCancellationAfterTheSummaryResponse(Settlement settlement) throws Exception {
        List<AgentMessage> canonical = transcript();
        CompletableFuture<ModelResponse> provider = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = new AgentModel() {
            public String id() { return "compaction-publication-fixture"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                calls.incrementAndGet();
                return provider;
            }
        };
        var store = RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision);
        AtomicInteger receipts = new AtomicInteger();
        CountDownLatch responseAdopted = new CountDownLatch(1);
        CountDownLatch releaseProjection = new CountDownLatch(1);
        var completion = Executors.newSingleThreadExecutor();
        try (var projector = new ConversationCompactionProjector(100_000, 4_096, model, store,
                ignored -> receipts.incrementAndGet(), messages -> {
                    if (messages.stream().anyMatch(message ->
                            "conversation-compaction".equals(message.metadata().get("context.kind")))) {
                        responseAdopted.countDown();
                        await(releaseProjection);
                        return 100;
                    }
                    return 100_000;
                })) {
            HarnessStepContext context = HarnessStepContext
                .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(30))
                .conversation(canonical)
                .cancellationToken(() -> false)
                .build();
            var result = projector.project(canonical, context).toCompletableFuture();
            var responseTask = completion.submit(() -> provider.complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("summary"), "Keep the original task and evidence.", List.of()))));
            try {
                assertThat(responseAdopted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(provider.isDone()).isTrue();
                assertThat(store.load()).isEmpty();
                assertThat(calls.get()).isEqualTo(1);
                switch (settlement) {
                    case CANCEL_PROJECTION -> {
                        assertThat(result.cancel(true)).isTrue();
                        assertThat(result.isCancelled()).isTrue();
                    }
                    case CLOSE_OWNER -> projector.close();
                    case COMPLETE -> { }
                }
            } finally {
                releaseProjection.countDown();
            }
            assertThat(responseTask.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(calls.get()).isEqualTo(1);
            if (settlement == Settlement.COMPLETE) {
                assertThat(result.get(10, TimeUnit.SECONDS)).isNotEmpty();
                assertThat(store.load()).get()
                    .extracting(ProductConversationCompactionState::revision).isEqualTo(1L);
                assertThat(receipts.get()).isEqualTo(1);
            } else {
                assertThat(result.isCompletedExceptionally()).isTrue();
                assertThat(store.load()).isEmpty();
                assertThat(receipts.get()).isZero();
            }
            assertThat(context.cancellationToken().isCancellationRequested()).isFalse();
            assertThat(canonical).hasSize(17);
        } finally {
            releaseProjection.countDown();
            completion.shutdownNow();
            assertThat(completion.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static List<AgentMessage> transcript() {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "System instructions."));
        for (int index = 0; index < 8; index++) {
            messages.add(AgentMessage.user(MessageId.of("user-" + index), "Request " + "u".repeat(16_384)));
            messages.add(AgentMessage.assistant(MessageId.of("assistant-" + index),
                    "Answer " + "a".repeat(16_384), List.of()));
        }
        return List.copyOf(messages);
    }
}
