package io.github.ohyusu.longo.testkit;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class CausalIntegrityRegressionTest {
    @Test
    void capacityRejectionPersistsOnlyTheIntentAndNeverRepeatsTheWrite() {
        var id = SessionId.of("bounded");
        var store = new InMemorySessionStore(1, 100, 2048);
        var writes = new AtomicInteger();
        var model = fixture("write", "later");
        var agent = agent(model)
                .tool(tool("write", EffectKind.WRITE, writes, ToolResult.success("a".repeat(4096))))
                .tool(tool("later", EffectKind.WRITE, writes, ToolResult.success("b"))).build();
        try (var runner = new SessionAgentRunner(id, store, AgentRunnerOptions.defaults())) {
            var result = runner.run(agent, AgentRequest.text("input"));
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("session.capacity-characters");
            assertThat(result.messages()).filteredOn(m -> m.role() == MessageRole.TOOL).hasSize(2);
            assertThat(store.page(SessionCursor.start(id), 10).toCompletableFuture().join().entries())
                    .extracting(e -> e.message().role()).containsExactly(MessageRole.USER, MessageRole.ASSISTANT);
        }
        try (var reopened = new SessionAgentRunner(id, store, AgentRunnerOptions.defaults())) {
            var result = reopened.run(agent, AgentRequest.text("again"));
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("session.unresolved-tool-outcome");
        }
        assertThat(writes).hasValue(1);
        assertThat(model.requests()).hasSize(1);
    }

    @Test
    void parallelSiblingsSettleInMemoryAfterTheFirstUnacknowledgedResult() {
        for (int stop : List.of(1, 2)) {
            var attempts = new AtomicInteger();
            var reads = new AtomicInteger();
            var options = AgentRunnerOptions.builder().maxToolConcurrency(3)
                    .parallelReadOnlyTools(Set.of("a", "b", "c")).build();
            var agent = agent(fixture("a", "b", "c"))
                    .tool(tool("a", EffectKind.READ_ONLY, reads, ToolResult.success("a")))
                    .tool(tool("b", EffectKind.READ_ONLY, reads, ToolResult.success("b")))
                    .tool(tool("c", EffectKind.READ_ONLY, reads, ToolResult.unknown("UNCERTAIN", "c"))).build();
            try (var runner = new AgentLoopRunner(options, (r,d,c) -> new CausalCommitter() {
                @Override public void commitToolResult(AgentMessage message) {
                    if (attempts.incrementAndGet() == stop) {
                        throw new CausalCommitException("lost", true, "receipt lost", null);
                    }
                }
            })) {
                var result = runner.run(agent, AgentRequest.text("read"));
                assertThat(reads).hasValue(3);
                assertThat(attempts).hasValue(stop);
                assertThat(result.termination()).isEqualTo(RunTermination.TOOL_OUTCOME_UNKNOWN);
                assertThat(result.terminalFailure().orElseThrow().commitOutcomeUnknown()).isTrue();
                assertThat(result.messages()).filteredOn(m -> m.role() == MessageRole.TOOL).hasSize(3);
            }
        }
    }

    @Test
    void toolStopAndJournalUncertaintyAreIndependentFacts() {
        for (boolean lost : List.of(false, true)) {
            for (var toolResult : List.of(ToolResult.terminalFailure("STOP", "failed"),
                    new ToolResult(ToolResult.Outcome.UNKNOWN, ToolResult.Disposition.STOP, "unknown", "UNKNOWN",
                            Map.of("runtime.result-admission.explanation", "x".repeat(2049))))) {
                var agent = agent(fixture("write"))
                        .tool(tool("write", EffectKind.WRITE, new AtomicInteger(), toolResult)).build();
                try (var runner = new AgentLoopRunner(AgentRunnerOptions.defaults(), (r,d,c) -> new CausalCommitter() {
                    @Override public void commitToolResult(AgentMessage message) {
                        throw new CausalCommitException("storage", lost, "receipt", null);
                    }
                })) {
                    var result = runner.run(agent, AgentRequest.text("write"));
                    var failure = result.terminalFailure().orElseThrow();
                    assertThat(failure.reasonCode()).isEqualTo(toolResult.errorCode());
                    assertThat(failure.commitOutcomeUnknown()).isEqualTo(lost);
                }
            }
        }
    }

    @Test
    void failedOutputAdmissionPreservesTheWriteButWithholdsItsDataAcrossReopen() {
        for (int count : List.of(127, 128)) {
            var id = SessionId.of("rejected");
            var store = new InMemorySessionStore();
            var model = fixture("write");
            var metadata = new HashMap<String, String>();
            for (int i = 0; i < count; i++) metadata.put("key" + i, "value");
            var executions = new AtomicInteger();
            var agent = agent(model).tool(Tool.builder("write").description("write").effect(EffectKind.WRITE)
                    .outputSchema("{\"type\":\"object\",\"required\":[\"ok\"]}")
                    .synchronous((i,c) -> {
                        executions.incrementAndGet();
                        return new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE,
                                "original", "", metadata, Optional.of("{\"wrong\":true}"));
                    }).build()).build();
            try (var runner = new SessionAgentRunner(id, store, AgentRunnerOptions.defaults())) {
                var result = runner.run(agent, AgentRequest.text("write"));
                assertThat(result.termination()).isEqualTo(RunTermination.TOOL_FAILURE);
                var fact = store.page(SessionCursor.start(id), 10).toCompletableFuture().join().entries().get(2).message();
                assertThat(fact.toolResult().orElseThrow().admission()).isEqualTo(ToolResult.ResultAdmission.REJECTED);
                assertThat(fact.toolResult().orElseThrow().outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
                assertThat(fact.toolResultPayload().orElseThrow().structuredJson()).contains("{\"wrong\":true}");
                assertThat(fact.metadata()).containsAllEntriesOf(metadata);
            }
            try (var runner = new SessionAgentRunner(id, store, AgentHarness.builder().build(), AgentRunnerOptions.defaults())) {
                assertThat(runner.run(agent, AgentRequest.text("read")).termination()).isEqualTo(RunTermination.COMPLETED);
            }
            var projected = model.requests().get(1).messages().stream().filter(m -> m.role() == MessageRole.TOOL)
                    .findFirst().orElseThrow();
            assertThat(projected.toolResultPayload().orElseThrow().structuredJson()).isEmpty();
            assertThat(projected.toolResultPayload().orElseThrow().requireTextOnly())
                    .contains("TOOL_OUTPUT_INVALID").doesNotContain("wrong", "original");
            assertThat(projected.metadata()).isEmpty();
            assertThat(executions).hasValue(1);
        }
    }

    @Test
    void lateFinalizationDoesNotCommit() {
        var now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        Clock clock = new Clock() {
            public Instant instant() { return now.get(); }
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
        };
        var commits = new AtomicInteger();
        var options = AgentRunnerOptions.builder().clock(clock).finalizationGate(ctx -> {
            now.set(ctx.deadline());
            return CompletableFuture.completedFuture(FinalizationDecision.accept());
        }).build();
        try (var runner = new AgentLoopRunner(options, (r,d,c) -> new CausalCommitter() {
            @Override public void commitFinal(AgentMessage message) { commits.incrementAndGet(); }
        })) {
            var model = new ScriptedModel("fixture").enqueue(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("answer"), "reply", List.of())));
            var result = runner.run(agent(model).build(), AgentRequest.text("ask"));
            assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("finalization.timeout");
            assertThat(commits).hasValue(0);
        }
    }

    private static Tool tool(String name, EffectKind effect, AtomicInteger dispatched, ToolResult result) {
        return Tool.builder(name).description(name).effect(effect).synchronous((invocation, context) -> {
            dispatched.incrementAndGet();
            return result;
        }).build();
    }

    private static Agent.Builder agent(ScriptedModel model) {
        return Agent.builder().id("test").instructions("reply").model(model);
    }

    private static ScriptedModel fixture(String... names) {
        var calls = Arrays.stream(names).map(name -> new ToolCall(ToolCallId.of(name), name, "{}")).toList();
        return new ScriptedModel("fixture")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("intent"), "", calls)))
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"), "ok", List.of())));
    }
}
