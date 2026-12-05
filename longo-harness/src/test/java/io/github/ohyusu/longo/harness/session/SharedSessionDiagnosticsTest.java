package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.diagnostics.AgentDiagnostics;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SharedSessionDiagnosticsTest {
    @Test
    void concurrentSessionsShareRecorderWithoutSharingExecutionOrBorrowedResourceOwnership() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var model = new BorrowedModel();
        var diagnostics = AgentDiagnostics.recording(AgentDiagnostics.Limits.defaults(), Map.of("host", "test"));
        var options = AgentRunnerOptions.builder().executor(executor).diagnostics(diagnostics).build();
        try (var owner = HarnessAgent.of(agent(model), AgentHarness.builder().build(), options);
                var first = owner.openSession(); var second = owner.openSession()) {
            var a = first.submit("private-first", "a");
            var b = second.submit("private-second", "b");
            assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
            // Both original calls reached the borrowed provider before either completed.
            assertThat(model.calls).hasValue(2);
            model.finish("private-second");
            model.finish("private-first");
            assertThat(await(first, a).text()).isEqualTo("answer:private-first");
            assertThat(await(second, b).text()).isEqualTo("answer:private-second");
            RunId firstRun = model.runs.get("private-first");
            RunId secondRun = model.runs.get("private-second");
            assertThat(firstRun).isNotEqualTo(secondRun);
            assertThat(replay(diagnostics, firstRun)).contains("private-first").doesNotContain("private-second");
            assertThat(replay(diagnostics, secondRun)).contains("private-second").doesNotContain("private-first");

            first.close();
            var followup = second.submit("still-second", "c");
            assertThat(await(second, followup).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(model.closes).hasValue(0);
            assertThat(executor.isShutdown()).isFalse();
            assertThat(replay(diagnostics, firstRun)).contains("private-first");
            assertThat(replay(diagnostics, model.runs.get("still-second")))
                    .contains("private-second", "still-second").doesNotContain("private-first");
        } finally {
            model.responses.values().forEach(response -> response.cancel(true));
            executor.shutdownNow();
        }
        assertThat(model.closes).hasValue(0);
    }

    @Test
    void sharedRecordingCapacityDoesNotBecomeSessionExecutionCapacity() throws Exception {
        var model = new BorrowedModel();
        var diagnostics = AgentDiagnostics.recording(new AgentDiagnostics.Limits(1, 8, 65_536, 32_768));
        var options = AgentRunnerOptions.builder().diagnostics(diagnostics).build();
        try (var owner = HarnessAgent.of(agent(model), AgentHarness.builder().build(), options);
                var first = owner.openSession(); var second = owner.openSession()) {
            assertThat(await(first, first.submit("one", "a")).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(await(second, second.submit("two", "b")).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(model.calls).hasValue(2);
            assertThat(new String(diagnostics.share(model.runs.get("one")), StandardCharsets.UTF_8))
                    .contains("\"droppedRunRecordings\":\"1\"");
            assertThatThrownBy(() -> diagnostics.share(model.runs.get("two")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("DIAGNOSTIC_NOT_RECORDED");
        }
    }

    private static String replay(AgentDiagnostics diagnostics, RunId run) {
        return new String(diagnostics.sensitiveReplay(run), StandardCharsets.UTF_8);
    }

    private static TurnOutcome await(AgentSession session, CommandReceipt receipt) throws Exception {
        return session.completion(receipt.targetTurn().orElseThrow().turnId()).toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static Agent agent(AgentModel model) {
        return Agent.builder().id("shared-diagnostics").instructions("Answer").model(model).build();
    }

    private static final class BorrowedModel implements AgentModel, AutoCloseable {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(2);
        final Map<String, RunId> runs = new ConcurrentHashMap<>();
        final Map<String, CompletableFuture<ModelResponse>> responses = new ConcurrentHashMap<>();

        @Override public String id() { return "borrowed-model"; }
        @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            String input = request.messages().stream().filter(message -> message.role() == MessageRole.USER)
                    .reduce((a, b) -> b).orElseThrow().requireTextOnly();
            runs.put(input, context.runId());
            calls.incrementAndGet();
            var response = new CompletableFuture<ModelResponse>();
            responses.put(input, response);
            entered.countDown();
            if (!input.startsWith("private-")) finish(input);
            return response;
        }
        void finish(String input) {
            responses.get(input).complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("answer-" + input), "answer:" + input, List.of())));
        }
        @Override public void close() { closes.incrementAndGet(); }
    }
}
