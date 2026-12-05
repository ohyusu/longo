package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.api.RunLimits;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolExecutionException;
import io.github.ohyusu.longo.api.tool.ToolFailureKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.effect.DurableToolExecutor;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.*;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Actual reducer/provider oracles; SQL concurrency is separately exercised against PostgreSQL. */
class DurableContextRefusalTest {
    private static final Instant NOW = Instant.parse("2026-10-28T00:00:00Z");
    @Test void proposalRefusalBecomesOriginalTerminalReceiptAndNeverEntersProvider() {
        var f = new Fixture(); var calls = new AtomicInteger();
        var actions = f.actions(new DurableAgentManagedRuntime() {
            @Override public PreparedSourceContext materializationSources(DurableAgentFrame frame, String effect, HarnessStepContext context) {
                calls.incrementAndGet(); throw new ExecutionRefused("context.source-invalidated");
            }
        });
        var input = f.initial(actions); var stopped = actions.materialize(input, "materialize");
        assertTrue(stopped.done()); assertEquals(RunTermination.REJECTED, actions.frame(stopped).outcome().termination());
        assertEquals("context.source-invalidated", actions.frame(stopped).outcome().reasonCode());
        assertEquals(stopped, actions.materialize(input, "materialize"));
        assertEquals(1, calls.get()); assertTrue(f.model.requests().isEmpty());
        assertTrue(f.store.receipt(input.runId(), "materialize", "materialize:result", input.frameRef()).isPresent());
    }
    @Test void revocationBeforeProviderEntryDoesNotInventAnOperationReceipt() {
        var f = new Fixture(); var revoked = new AtomicBoolean(); var checks = new AtomicInteger();
        var runtime = new DurableAgentManagedRuntime() {
            @Override public void beforeNewExternalInvocation(DurableAgentFrame frame, DurableEffectContext context) {
                checks.incrementAndGet(); if (revoked.get()) throw new ExecutionRefused("context.source-invalidated");
            }
        };
        var actions = f.actions(runtime); var pending = actions.materialize(f.initial(actions), "materialize");
        revoked.set(true);
        var refused = assertThrows(DurableAgentManagedRuntime.ExecutionRefused.class,
                () -> actions.provider(pending, "provider"));
        assertEquals("context.source-invalidated", refused.reasonCode());
        assertTrue(f.store.receipt(pending.runId(), "provider", "provider", pending.frameRef()).isEmpty());
        assertTrue(f.store.receipt(pending.runId(), "provider", "provider:result", pending.frameRef()).isEmpty());
        assertInstanceOf(EffectReconcileOutcome.StillUnknown.class, actions.reconcileProvider(pending, "provider"));
        assertEquals(1, checks.get()); assertTrue(f.model.requests().isEmpty());
    }
    @Test void revocationAfterProviderResponseSelectsStopPreservesUsageAndNeverAdoptsAnswer() {
        var f = new Fixture(); var selections = new AtomicInteger();
        var runtime = new DurableAgentManagedRuntime() {
            @Override public boolean resultSelectionEnabled(DurableAgentFrame originalInput) { return true; }
            @Override public Optional<String> selectResult(ResultSelection selection) {
                selections.incrementAndGet();
                assertTrue(selection.stopRefs().containsKey("context.source-invalidated"));
                String chosen = selection.operation().equals("provider") ? selection.stopRefs().get("context.source-invalidated") : selection.allowRef();
                f.store.confirm(selection.input().runId(), selection.effectId(), selection.operation() + ":result", selection.input().frameRef(), chosen);
                return Optional.of(chosen);
            }
        };
        var actions = f.actions(runtime); var pending = actions.materialize(f.initial(actions), "materialize");
        var stopped = actions.provider(pending, "provider");
        assertTrue(stopped.done()); var frame = actions.frame(stopped);
        assertEquals(RunTermination.REJECTED, frame.outcome().termination());
        assertEquals("context.source-invalidated", frame.outcome().reasonCode());
        var state = DurableAgentStateCodec.decode(frame.agentState(), RunLimits.defaults());
        assertEquals(ModelUsage.tokens(7, 9), state.usage());
        assertTrue(state.messages().stream().noneMatch(m -> m.id().equals(MessageId.of("secret-answer"))));
        assertEquals(1, f.model.requests().size()); int originalSelections = selections.get();
        assertEquals(stopped, actions.provider(pending, "provider")); assertEquals(originalSelections, selections.get());
    }
    @Test void revisionConflictAtMaterializationSelectsOriginalStopWithoutProvider() {
        var f = new Fixture();
        var actions = f.actions(new DurableAgentManagedRuntime() {
            @Override public boolean resultSelectionEnabled(DurableAgentFrame originalInput) { return true; }
            @Override public Optional<String> selectResult(ResultSelection selection) {
                String chosen = selection.stopRefs().get("context.revision-conflict");
                assertNotNull(chosen);
                f.store.confirm(selection.input().runId(), selection.effectId(), selection.operation() + ":result", selection.input().frameRef(), chosen);
                return Optional.of(chosen);
            }
        });
        var input = f.initial(actions); var result = actions.materialize(input, "materialize");
        assertTrue(result.done()); assertEquals("context.revision-conflict", actions.frame(result).outcome().reasonCode());
        assertEquals(result, actions.materialize(input, "materialize")); assertTrue(f.model.requests().isEmpty());
    }
    @Test void uncertainSelectionFailureNeverFabricatesKnownRefusalReceipt() {
        var f = new Fixture();
        var actions = f.actions(new DurableAgentManagedRuntime() {
            @Override public boolean resultSelectionEnabled(DurableAgentFrame originalInput) { return true; }
            @Override public Optional<String> selectResult(ResultSelection selection) { throw new IllegalStateException("source SQL unavailable"); }
        });
        var input = f.initial(actions);
        assertThrows(IllegalStateException.class, () -> actions.materialize(input, "materialize"));
        assertTrue(f.store.receipt(input.runId(), "materialize", "materialize", input.frameRef()).isPresent());
        assertTrue(f.store.receipt(input.runId(), "materialize", "materialize:result", input.frameRef()).isEmpty());
        assertTrue(f.model.requests().isEmpty());
    }
    @Test void committedProviderReceiptRemainsReadableAfterNewDispatchIsRevoked() {
        var f = new Fixture(); var revoked = new AtomicBoolean(); var checks = new AtomicInteger();
        var runtime = vetoAfter(revoked, checks);
        var actions = f.actions(runtime);
        var pending = actions.materialize(f.initial(actions), "materialize");
        var expected = actions.provider(pending, "provider");
        int admittedChecks = checks.get();
        revoked.set(true);
        assertEquals(expected, actions.provider(pending, "provider"));
        // Recover the original raw receipt, not just an already reduced result.
        f.store.receipts.remove(pending.runId() + "/provider/provider:result");
        assertEquals(expected, actions.provider(pending, "provider"));
        assertEquals(admittedChecks, checks.get());
        assertEquals(1, f.model.requests().size());
        assertEquals(ModelUsage.tokens(7, 9),
                DurableAgentStateCodec.decode(actions.frame(expected).agentState(), RunLimits.defaults()).usage());
    }

    @Test void toolWriteWithLostAcknowledgementRemainsUnresolvedWhenRedispatchIsRevoked() {
        var writes = new AtomicInteger(); var targetCalls = new AtomicInteger();
        var f = new ToolFixture((invocation, context) -> {
            targetCalls.incrementAndGet();
            // The target is idempotent: a legitimate retry would return the original result.
            if (writes.compareAndSet(0, 1)) {
                throw new ToolExecutionException(ToolFailureKind.UNKNOWN, "target.ack_lost",
                        "The write committed but its response was lost");
            }
            return ToolResult.success("committed-write");
        });
        var revoked = new AtomicBoolean(); var checks = new AtomicInteger();
        var actions = f.actions(vetoAfter(revoked, checks));
        var pending = f.toolInput(actions);
        var unknown = assertThrows(ToolExecutionException.class, () -> actions.tool(pending, "tool"));
        assertEquals(ToolFailureKind.UNKNOWN, unknown.kind());
        assertEquals(1, writes.get());
        assertTrue(f.store.receipt(pending.runId(), "tool", "tool", pending.frameRef()).isEmpty());
        revoked.set(true);
        assertThrows(DurableAgentManagedRuntime.ExecutionRefused.class, () -> actions.tool(pending, "tool"));
        assertEquals(1, writes.get(), "Revocation must not repeat the write");
        assertEquals(1, targetCalls.get(), "Revocation must not enter even an idempotent target again");
        assertTrue(f.store.receipt(pending.runId(), "tool", "tool", pending.frameRef()).isEmpty(),
                "An attempt-local refusal is not proof of the original operation's outcome");
        assertTrue(f.store.receipt(pending.runId(), "tool", "tool:result", pending.frameRef()).isEmpty());
        assertInstanceOf(EffectReconcileOutcome.StillUnknown.class, actions.reconcileTool(pending, "tool"));
    }

    @Test void committedToolReceiptRemainsReadableAfterNewDispatchIsRevoked() {
        var writes = new AtomicInteger();
        var f = new ToolFixture((invocation, context) -> {
            writes.incrementAndGet();
            return ToolResult.success("committed-write");
        });
        var revoked = new AtomicBoolean(); var checks = new AtomicInteger();
        var actions = f.actions(vetoAfter(revoked, checks));
        var pending = f.toolInput(actions);
        var expected = actions.tool(pending, "tool");
        assertTrue(expected.done());
        int admittedChecks = checks.get();
        revoked.set(true);
        assertEquals(expected, actions.tool(pending, "tool"));
        f.store.receipts.remove(pending.runId() + "/tool/tool:result");
        assertEquals(new EffectReconcileOutcome.ConfirmedResult<>(expected), actions.reconcileTool(pending, "tool"));
        assertEquals(expected, actions.tool(pending, "tool"));
        assertEquals(admittedChecks, checks.get(), "Receipt recovery must not require new dispatch permission");
        assertEquals(1, writes.get());
        assertEquals(1, f.model.requests().size());
    }

    @Test void toolWriteWithLostAcknowledgementRemainsUnresolvedWhenDeadlineCrossesInsideDispatch() {
        var writes = new AtomicInteger(); var targetCalls = new AtomicInteger();
        var f = new ToolFixture((invocation, context) -> {
            targetCalls.incrementAndGet();
            if (writes.compareAndSet(0, 1)) {
                throw new ToolExecutionException(ToolFailureKind.UNKNOWN, "target.ack_lost",
                        "The write committed but its response was lost");
            }
            return ToolResult.success("committed-write");
        });
        var clock = new CrossingClock();
        var actions = f.actions(new DurableAgentManagedRuntime() {}, clock);
        var pending = f.toolInput(actions);
        assertThrows(ToolExecutionException.class, () -> actions.tool(pending, "tool"));
        assertEquals(1, writes.get());

        // The outer ProcessActions check sees a live deadline. The next read,
        // inside Bridge, sees expiry. No sleep or scheduling race is involved.
        clock.crossAfterNextRead(actions.frame(pending).deadlineBound());
        var expired = assertThrows(IllegalStateException.class, () -> actions.tool(pending, "tool"));
        assertTrue(expired.getMessage().contains("without a confirmed Effect receipt"));
        assertEquals(2, clock.readsAfterArming());
        assertEquals(1, writes.get());
        assertEquals(1, targetCalls.get());
        assertTrue(f.store.receipt(pending.runId(), "tool", "tool", pending.frameRef()).isEmpty());
        assertTrue(f.store.receipt(pending.runId(), "tool", "tool:result", pending.frameRef()).isEmpty());
        assertInstanceOf(EffectReconcileOutcome.StillUnknown.class, actions.reconcileTool(pending, "tool"));
    }

    @Test void originalToolReceiptRecoversBeforeAnyNewDeadlineCheck() {
        var writes = new AtomicInteger();
        var f = new ToolFixture((invocation, context) -> {
            writes.incrementAndGet();
            return ToolResult.success("committed-write");
        });
        var clock = new CrossingClock();
        var actions = f.actions(new DurableAgentManagedRuntime() {}, clock);
        var pending = f.toolInput(actions);
        var expected = actions.tool(pending, "tool");
        f.store.receipts.remove(pending.runId() + "/tool/tool:result");

        clock.crossAfterNextRead(actions.frame(pending).deadlineBound());
        assertEquals(expected, actions.tool(pending, "tool"));
        assertEquals(0, clock.readsAfterArming(), "Raw receipt replay uses its original observation time");
        assertEquals(1, writes.get());
        assertEquals(1, f.model.requests().size());
    }

    private static DurableAgentManagedRuntime vetoAfter(AtomicBoolean revoked, AtomicInteger checks) {
        return new DurableAgentManagedRuntime() {
            @Override public void beforeNewExternalInvocation(DurableAgentFrame frame, DurableEffectContext context) {
                checks.incrementAndGet();
                if (revoked.get()) throw new ExecutionRefused("context.source-invalidated");
            }
        };
    }

    private static final class CrossingClock extends Clock {
        private Instant deadline;
        private int reads;

        void crossAfterNextRead(Instant value) {
            deadline = Objects.requireNonNull(value);
            reads = 0;
        }

        int readsAfterArming() {
            return reads;
        }

        @Override public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override public Clock withZone(ZoneId zone) {
            if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException("This test clock uses UTC");
            return this;
        }

        @Override public Instant instant() {
            if (deadline == null) return NOW;
            return ++reads == 1 ? deadline.minusNanos(1) : deadline.plusNanos(1);
        }
    }

    private static final class ToolFixture {
        final TestEvidenceStore store = new TestEvidenceStore();
        final ScriptedModel model = new ScriptedModel("model", new ModelCapabilities(true, true))
                .enqueue(new ModelResponse(AgentMessage.assistant(MessageId.of("write-request"), "",
                        List.of(new ToolCall(ToolCallId.of("write-call"), "write", "{}"))),
                        Optional.empty(), ModelResponseStatus.COMPLETE, "tool_calls", ModelUsage.tokens(3, 4), Map.of()));
        final DurableAgentDeployment deployment;

        ToolFixture(DurableToolExecutor executor) {
            Tool tool = Tool.builder("write").description("Writes the original business operation")
                    .effect(EffectKind.WRITE).completesRun()
                    .synchronous((invocation, context) -> { throw new AssertionError("Use the durable binding"); })
                    .build();
            Agent agent = Agent.builder().id("refused-write").version("1").instructions("Write")
                    .model(model).tool(tool).build();
            var binding = DurableToolBinding.retry(
                    new ResolvedTool(ContributionIdentity.of("harness.agent:refused-write", "1"), tool),
                    "b".repeat(64), EffectRecoveryPlan.retry(3, Duration.ofMillis(1), Duration.ofSeconds(30)), executor);
            deployment = new DurableAgentDeployment(agent,
                    AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(),
                    "0".repeat(64), List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))),
                    List.of(binding), new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        }

        DurableAgentProcessActions actions(DurableAgentManagedRuntime runtime) {
            return actions(runtime, Clock.fixed(NOW, ZoneOffset.UTC));
        }

        DurableAgentProcessActions actions(DurableAgentManagedRuntime runtime, Clock clock) {
            return new DurableAgentProcessActions(digest -> Optional.of(deployment), store, clock, runtime);
        }

        DurableAgentContinuation toolInput(DurableAgentProcessActions actions) {
            var initial = actions.initial(DurableAgentProcess.initialFrame(deployment, AgentRequest.text("write once"),
                    RunId.of(UUID.randomUUID().toString()), NOW));
            var pending = actions.provider(actions.materialize(initial, "materialize"), "provider");
            assertEquals("TOOL", pending.route());
            return pending;
        }
    }

    private static final class Fixture {
        final TestEvidenceStore store = new TestEvidenceStore();
        final ScriptedModel model = new ScriptedModel("model").enqueue(new ModelResponse(
                AgentMessage.assistant(MessageId.of("secret-answer"), "not admitted after revocation", List.of()),
                Optional.of("original-call"), ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(7, 9), Map.of()));
        final Agent agent = Agent.builder().id("context-refusal").version("1").instructions("Answer").model(model).build();
        final DurableAgentDeployment deployment = new DurableAgentDeployment(agent, AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(),
                "0".repeat(64), List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
        DurableAgentProcessActions actions(DurableAgentManagedRuntime runtime) {
            return new DurableAgentProcessActions(digest -> Optional.of(deployment), store, Clock.fixed(NOW, ZoneOffset.UTC), runtime);
        }
        DurableAgentContinuation initial(DurableAgentProcessActions actions) {
            return actions.initial(DurableAgentProcess.initialFrame(deployment, AgentRequest.text("question"), RunId.of(UUID.randomUUID().toString()), NOW));
        }
    }
}
