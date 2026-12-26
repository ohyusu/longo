package io.github.ohyusu.longo.harness.step;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.AgentLoopRunner;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class SourceGuardedToolDispatchTest {
    enum Exit { ACCEPT, CANCEL, TIMEOUT }

    @ParameterizedTest
    @EnumSource(Exit.class)
    void sourceCheckCannotReleaseALateWriteAfterSettlement(Exit exit) throws Exception {
        runGuardedWrite(exit, false);
    }

    @ParameterizedTest
    @EnumSource(Exit.class)
    void finalClockReadCannotReleaseALateWriteAfterSettlement(Exit exit) throws Exception {
        runGuardedWrite(exit, true);
    }

    private static void runGuardedWrite(Exit exit, boolean blockClock) throws Exception {
        var checking = new CompletableFuture<Thread>();
        var release = new CompletableFuture<Void>();
        var entries = new AtomicInteger();
        Tool write = Tool.builder("write").description("count handler entries").effect(EffectKind.WRITE)
                .timeout(exit == Exit.TIMEOUT ? Duration.ofSeconds(1) : Duration.ofMinutes(1))
                .completesRun().synchronous((invocation, context) -> {
                    entries.incrementAndGet();
                    return ToolResult.success("written");
                }).build();
        Runnable pause = () -> {
            checking.complete(Thread.currentThread());
            release.orTimeout(10, SECONDS).join();
        };
        var clockReader = new AtomicReference<Thread>();
        Tool guarded = SourceGuardedTools.bind(write, permit(() -> {
            if (blockClock) clockReader.set(Thread.currentThread());
            else pause.run();
        }));
        // Only pause the dispatch worker's first clock read after the source check.
        // The waiting thread can still retire that invocation on a fixed clock.
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return Clock.fixed(Instant.EPOCH, zone); }
            @Override public Instant instant() {
                if (clockReader.compareAndSet(Thread.currentThread(), null)) pause.run();
                return Instant.EPOCH;
            }
        };
        var options = AgentRunnerOptions.builder().clock(clock).build();
        Thread worker;
        try (var runner = new AgentLoopRunner(options)) {
            var handle = runner.start(agent(guarded), AgentRequest.text("run"));
            worker = checking.get(5, SECONDS);
            if (exit == Exit.ACCEPT) {
                release.complete(null);
            } else if (exit == Exit.CANCEL) {
                assertThat(handle.cancel("stop").toCompletableFuture().get(5, SECONDS).accepted()).isTrue();
            }
            var result = handle.result().toCompletableFuture().get(5, SECONDS);
            if (exit == Exit.ACCEPT) {
                assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            } else {
                assertThat(result.termination()).isEqualTo(RunTermination.TOOL_OUTCOME_UNKNOWN);
                assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo(exit == Exit.CANCEL
                        ? "TOOL_CANCELLED_OUTCOME_UNKNOWN" : "TOOL_TIMEOUT_OUTCOME_UNKNOWN");
            }
        } finally {
            release.complete(null);
        }
        // Waiting for the worker proves the post-admission path has actually returned.
        worker.join(SECONDS.toMillis(5));
        assertThat(worker.isAlive()).isFalse();
        assertThat(entries).hasValue(exit == Exit.ACCEPT ? 1 : 0);
    }

    private static LocalSourcePermit permit(Runnable check) {
        return new LocalSourcePermit() {
            public AdmissionDecision admitTool(ToolInvocation invocation, ToolExecutionContext context) {
                check.run();
                return AdmissionDecision.accept();
            }

            public StepSourceEvidence sourceEvidence() { return StepSourceEvidence.NONE; }
            public AdmissionDecision admitProvider(ModelRequest request, ModelCallContext context) {
                return AdmissionDecision.accept();
            }
            public AdmissionDecision observeProvider(ModelResponse response) { return AdmissionDecision.accept(); }
            public AdmissionDecision beforeCausalAppend(CausalBoundary boundary, List<SessionEntry> entries) {
                return AdmissionDecision.accept();
            }
        };
    }

    private static Agent agent(Tool tool) {
        AgentModel model = new AgentModel() {
            public String id() { return "source-guard"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                var call = new ToolCall(ToolCallId.of("c1"), "write", "{}");
                return CompletableFuture.completedFuture(
                        ModelResponse.completed(AgentMessage.assistant(MessageId.of("m1"), "", List.of(call))));
            }
        };
        return Agent.builder().id("guard-test").model(model).instructions("write once").tool(tool).build();
    }
}
