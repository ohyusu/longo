package io.github.ohyusu.longo.harness.session;

import java.util.function.BiFunction;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.RunModelCallScope;
import io.github.ohyusu.longo.core.interpreter.RunStepAuthority;
import io.github.ohyusu.longo.harness.AgentHarness;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SessionContextRunScopeTest {
    @Test
    void pendingOriginalSideCallDoesNotOccupyNextSessionTurnOrMoveItsUsage() throws Exception {
        var pending = new CompletableFuture<ModelResponse>();
        var calls = new AtomicInteger();
        var scopeRef = new AtomicReference<RunModelCallScope>();
        var sideRef = new AtomicReference<RunModelCallScope.Call>();
        AgentModel model = model((request, context) -> context.turnId().value().equals("summary") ? pending
                : CompletableFuture.completedFuture(answer("ordinary-" + calls.incrementAndGet(), 2)));
        Agent agent = Agent.builder().id("session-context").instructions("Answer").model(model).build();
        try (var runner = new SessionAgentRunner(SessionId.of("context"), new InMemorySessionStore(), AgentRunnerOptions.defaults())) {
            var first = runner.start(agent, AgentRequest.text("first"), new SessionAgentRunner.LocalObserver() {
                @Override public void modelCalls(RunModelCallScope scope) {
                    scopeRef.set(scope);
                    sideRef.set(scope.submit(TurnId.of("summary"), model, request(), Optional.empty(),
                            RunStepAuthority.UNRESTRICTED, ignored -> {}));
                }
            });
            var original = first.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(sideRef.get().result().toCompletableFuture()).isNotDone();
            var next = runner.start(agent, AgentRequest.text("second")).result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(next.text()).isEqualTo("ordinary-2");
            assertThat(next.runId()).isNotEqualTo(original.runId());
            assertThat(next.usage().inputTokens()).isEqualTo(2);
            assertThat(original.usage().complete()).isFalse();
            pending.complete(answer("summary-response", 7));
            sideRef.get().result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(sideRef.get().context().runId()).isEqualTo(original.runId());
            assertThat(scopeRef.get().snapshot().usage().inputTokens()).isEqualTo(9);
            assertThat(original.usage().inputTokens()).isEqualTo(2);
            assertThat(next.usage().inputTokens()).isEqualTo(2);
            assertThat(calls).hasValue(2);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sessionRunnerCloseRevokesSideCallRetainedAfterOrdinaryRunCompletion(boolean holdProviderPrefix) throws Exception {
        var mainEntered = new CountDownLatch(1);
        var sideEntered = new CountDownLatch(1);
        var main = new CompletableFuture<ModelResponse>();
        var side = new CompletableFuture<ModelResponse>();
        var returnSide = new CompletableFuture<Void>();
        var sideSettled = new CountDownLatch(1);
        var scopeRef = new AtomicReference<RunModelCallScope>();
        var sideRef = new AtomicReference<RunModelCallScope.Call>();
        side.whenComplete((response, failure) -> sideSettled.countDown());
        if (!holdProviderPrefix) returnSide.complete(null);
        AgentModel model = model((request, context) -> {
            if (context.turnId().value().equals("summary")) {
                sideEntered.countDown();
                returnSide.join();
                return side;
            }
            mainEntered.countDown();
            return main;
        });
        var options = AgentRunnerOptions.builder().modelCallsBinding(scope -> {
            scopeRef.set(scope);
            sideRef.set(scope.submit(TurnId.of("summary"), model, request(), Optional.empty(),
                    RunStepAuthority.UNRESTRICTED, ignored -> {}));
        }).build();
        Agent agent = Agent.builder().id("session-runner-close").instructions("Answer").model(model).build();
        try (var runner = new SessionAgentRunner(SessionId.of("runner-close"), new InMemorySessionStore(), options)) {
            var run = runner.start(agent, AgentRequest.text("first"));
            assertThat(mainEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(sideEntered.await(5, TimeUnit.SECONDS)).isTrue();
            main.complete(answer("ordinary-runner", 2));
            var original = run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(sideRef.get().result().toCompletableFuture()).isNotDone();

            runner.close();

            assertThat(scopeRef.get().snapshot().revoked()).isTrue();
            assertThat(sideRef.get().context().cancellationToken().isCancellationRequested()).isTrue();
            assertThat(sideRef.get().result().toCompletableFuture()).isCompletedExceptionally().isNotCancelled();
            if (holdProviderPrefix) {
                assertThat(side).isNotDone();
                returnSide.complete(null);
            }
            assertThat(sideSettled.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(side).isCancelled();
            assertThat(original.usage().inputTokens()).isEqualTo(2);
            assertThat(original.usage().complete()).isFalse();
        } finally {
            returnSide.complete(null);
            main.complete(answer("cleanup-runner-main", 0));
            side.complete(answer("cleanup-runner-side", 0));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sessionOwnerCloseRevokesSideCallRetainedAfterOrdinaryTurnCompletion(boolean holdProviderPrefix) throws Exception {
        var mainEntered = new CountDownLatch(1);
        var sideEntered = new CountDownLatch(1);
        var main = new CompletableFuture<ModelResponse>();
        var side = new CompletableFuture<ModelResponse>();
        var returnSide = new CompletableFuture<Void>();
        var sideSettled = new CountDownLatch(1);
        var sideCalls = new AtomicInteger();
        side.whenComplete((response, failure) -> sideSettled.countDown());
        if (!holdProviderPrefix) returnSide.complete(null);
        AgentModel model = model((request, context) -> {
            if (context.turnId().value().equals("summary")) {
                sideCalls.incrementAndGet();
                sideEntered.countDown();
                // A Provider may return its physical Future only after owner close.
                // The fixture deliberately ignores the interruption until released.
                returnSide.join();
                return side;
            }
            mainEntered.countDown(); return main;
        });
        Agent agent = Agent.builder().id("session-close").instructions("Answer").model(model).build();
        try (var session = new AgentSession(agent, AgentHarness.builder().build(), AgentRunnerOptions.defaults(), 2)) {
            var admitted = session.submit("first", "original");
            assertThat(mainEntered.await(5, TimeUnit.SECONDS)).isTrue();
            RunModelCallScope scope;
            synchronized (session.lock) { scope = session.turns.get(admitted.targetTurn().orElseThrow().turnId()).modelCalls; }
            assertThat(scope).isNotNull();
            var prepared = scope.submit(TurnId.of("summary"), model, request(), Optional.empty(),
                    RunStepAuthority.UNRESTRICTED, ignored -> {});
            assertThat(sideEntered.await(5, TimeUnit.SECONDS)).isTrue();
            main.complete(answer("ordinary", 2));
            assertThat(session.completion(admitted.targetTurn().orElseThrow().turnId()).toCompletableFuture().get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(prepared.result().toCompletableFuture()).isNotDone();
            session.close();
            assertThat(scope.snapshot().revoked()).isTrue();
            assertThat(prepared.context().cancellationToken().isCancellationRequested()).isTrue();
            assertThatThrownBy(() -> prepared.result().toCompletableFuture().join())
                .hasRootCauseMessage("Model call was cancelled after dispatch may have started; provider acceptance, response, and cost are unknown");
            if (holdProviderPrefix) {
                assertThat(side).isNotDone();
                returnSide.complete(null);
            }
            // Owner close selects the original logical UNKNOWN and revokes
            // admission; cancellation of a late-bound raw stage is a separate
            // observation. Demand the actual cancellation, within a fixed bound.
            assertThat(sideSettled.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(side).isCancelled();
            assertThat(sideCalls).hasValue(1);
            assertThat(prepared.result().toCompletableFuture()).isCompletedExceptionally().isNotCancelled();
            assertThat(scope.snapshot().usage().complete()).isFalse();
        } finally {
            returnSide.complete(null);
            main.complete(answer("cleanup-main", 0));
            side.complete(answer("cleanup-side", 0));
        }
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("summary-input"), "prepare context")), List.of(), Map.of());
    }
    private static ModelResponse answer(String text, int input) {
        return new ModelResponse(AgentMessage.assistant(MessageId.of(text), text, List.of()), Optional.empty(),
                ModelResponseStatus.COMPLETE, "stop", new ModelUsage(input, 1, BigDecimal.ZERO), Map.of());
    }
    private static AgentModel model(BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> body) {
        return new AgentModel() {
            public String id() { return "session-context-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> events) {
                return body.apply(request, context);
            }
        };
    }
}
