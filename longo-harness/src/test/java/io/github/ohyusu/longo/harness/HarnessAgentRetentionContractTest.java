package io.github.ohyusu.longo.harness;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.harness.session.AgentSession;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.harness.session.SessionCapacityException;
import io.github.ohyusu.longo.harness.session.TurnStatus;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HarnessAgentRetentionContractTest {
    @Test
    void closingSessionsDoesNotRefundOwnerCapacityOrForgetOriginalReceipts() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        HarnessAgent owner = owner(modelCalls);
        try (owner) {
            assertThat(owner.remainingSessionCapacity()).isEqualTo(64);
            AgentSession first = owner.openSession(1);
            assertThat(owner.remainingSessionCapacity()).isEqualTo(63);
            CommandReceipt original = first.submit("retained input", "original-key");
            assertThat(first.completion(original.targetTurn().orElseThrow().turnId()).toCompletableFuture().get(5, TimeUnit.SECONDS).status())
                .isEqualTo(TurnStatus.SUCCEEDED);
            first.close();
            assertThat(owner.remainingSessionCapacity()).isEqualTo(63);
            for (int i = 1; i < 64; i++) {
                owner.openSession(1).close();
            }

            assertThat(owner.remainingSessionCapacity()).isZero();
            assertThatThrownBy(owner::openSession).isInstanceOf(SessionCapacityException.class);
            assertThat(first.snapshot().closed()).isTrue();
            assertThat(first.receipt("original-key")).containsSame(original);
            assertThat(first.submit("retained input", "original-key")).isSameAs(original);
            assertThat(first.snapshot().turns()).hasSize(1);
            assertThat(modelCalls).hasValue(1);
        }
        assertThat(owner.remainingSessionCapacity()).isZero();
    }

    @Test
    void rejectedSessionConfigurationDoesNotConsumeALifetimeSlot() {
        AtomicInteger modelCalls = new AtomicInteger();
        try (HarnessAgent owner = owner(modelCalls)) {
            assertThatThrownBy(() -> owner.openSession(0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> owner.openSession(1025)).isInstanceOf(IllegalArgumentException.class);
            for (int i = 0; i < 64; i++) {
                assertThat(owner.openSession(1).snapshot().closed()).isFalse();
            }
            assertThatThrownBy(() -> owner.openSession(1)).isInstanceOf(SessionCapacityException.class);
            assertThat(modelCalls).hasValue(0);
        }
    }

    @Test
    void concurrentOpenAndCloseCompeteForOneRemainingLifetimeSlot() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        ExecutorService clients = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (HarnessAgent owner = owner(modelCalls)) {
            for (int i = 0; i < 63; i++) {
                owner.openSession(1).close();
            }
            Future<Boolean> first = clients.submit(() -> openThenClose(owner, ready, start));
            Future<Boolean> second = clients.submit(() -> openThenClose(owner, ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(true, false);
            assertThatThrownBy(() -> owner.openSession(1)).isInstanceOf(SessionCapacityException.class);
            assertThat(modelCalls).hasValue(0);
        } finally {
            start.countDown();
            clients.shutdownNow();
        }
    }

    private static boolean openThenClose(HarnessAgent owner, CountDownLatch ready, CountDownLatch start)
            throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("Timed out releasing concurrent open calls");
        }
        try (AgentSession session = owner.openSession(1)) {
            assertThat(session.snapshot().closed()).isFalse();
            return true;
        } catch (SessionCapacityException exhausted) {
            return false;
        }
    }

    private static HarnessAgent owner(AtomicInteger calls) {
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "owner-retention-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                int ordinal = calls.incrementAndGet();
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "answer-" + ordinal), "done", List.of())));
            }
        };
        Agent definition =
                Agent.builder().id("owner-retention-agent").instructions("Answer accurately").model(model).build();
        return HarnessAgent.of(definition, AgentHarness.builder().build());
    }
}
