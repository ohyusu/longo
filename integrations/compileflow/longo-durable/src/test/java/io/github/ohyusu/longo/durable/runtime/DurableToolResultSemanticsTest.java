package io.github.ohyusu.longo.durable.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.FinalizationDecision;
import io.github.ohyusu.longo.api.admission.FinalizationGate;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolExecutionException;
import io.github.ohyusu.longo.api.tool.ToolFailureKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class DurableToolResultSemanticsTest {
    private static final Instant NOW = Instant.parse("2026-10-20T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final ModelUsage FIRST_USAGE = new ModelUsage(11, 7, new BigDecimal("0.031"));
    private static final ModelUsage SECOND_USAGE = new ModelUsage(13, 5, new BigDecimal("0.043"));
    private static final ModelUsage TWO_TURN_USAGE = new ModelUsage(24, 12, new BigDecimal("0.074"));

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void localAndDurableShareToolResultContracts(Case contract) {
        Fixture local = new Fixture(contract, false);
        try (var runner = AgentRunners.create(AgentRunnerOptions.builder().finalizationGate(local.gate).build())) {
            var localResult = runner.run(local.agent, local.request);
            Fixture durable = new Fixture(contract, false);
            DurableAgentFrame durableResult = durable.run();
            var state = DurableAgentStateCodec.decode(durableResult.agentState(), durable.request.limits());
            assertThat(localResult.termination()).isEqualTo(contract.termination());
            assertThat(durableResult.outcome().termination()).isEqualTo(contract.termination());
            assertThat(localResult
                .terminalFailure()
                .map(failure -> failure.reasonCode())
                .orElse(""))
                .isEqualTo(contract.reasonCode());
            assertThat(
                    durableResult.outcome().termination() == RunTermination.COMPLETED ? "" : durableResult
                        .outcome()
                        .reasonCode())
                .isEqualTo(contract.reasonCode());
            if (contract.termination() != RunTermination.COMPLETED) {
                assertThat(durableResult.outcome().reason())
                    .isEqualTo(localResult.terminalFailure().orElseThrow().reason())
                    .isNotBlank()
                    .hasSizeLessThanOrEqualTo(2048);
            }
            AgentTranscript.persisted(localResult.messages());
            AgentTranscript.persisted(state.messages());
            var localTools =
                    localResult
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.TOOL)
                .toList();
            var durableTools = state
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.TOOL)
                .toList();
            assertThat(localTools).hasSize(2);
            assertThat(durableTools).hasSize(2);
            for (int index = 0; index < 2; index++) {
                assertThat(durableTools.get(index).toolResult()).isEqualTo(localTools.get(index).toolResult());
                assertThat(durableTools.get(index).toolResultPayload()).isEqualTo(localTools
                    .get(index)
                    .toolResultPayload());
            }
            assertThat(local.firstCalls).hasValue(1);
            assertThat(durable.firstCalls).hasValue(1);
            assertThat(local.laterWrites).hasValue(contract.laterWrites());
            assertThat(durable.laterWrites).hasValue(contract.laterWrites());
            assertThat(local.model.requests()).hasSize(contract.providerCalls());
            assertThat(durable.model.requests()).hasSize(contract.providerCalls());
            assertThat(state.providerTurns()).isEqualTo(contract.providerCalls());
            // Reserved calls include the skipped tail.
            assertThat(state.toolCalls()).isEqualTo(2);
            ModelUsage expectedUsage = contract.providerCalls() == 1 ? FIRST_USAGE : TWO_TURN_USAGE;
            assertThat(state.usage()).isEqualTo(expectedUsage);
            assertThat(localResult.usage()).isEqualTo(expectedUsage);
            assertThat(durable.gateCalls).hasValue(local.gateCalls.get());
            if (contract.completesRun() && contract.providerCalls() == 1
                    && contract.termination() == RunTermination.COMPLETED) {
                AgentMessage tail = state.messages().get(state.messages().size() - 1);
                assertThat(tail.requireTextOnly()).isEqualTo(localResult.text());
                assertThat(tail.metadata())
                    .containsEntry("runtime.output.kind", "tool-completion")
                    .containsEntry("runtime.completion.tool-call", "first-call");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("terminalCases")
    void toolReceiptsReplayTheSameTerminalFrameWithoutRedispatchOrUsageAccounting(Case contract) {
        Fixture fixture = new Fixture(contract, false);
        var input = fixture.toolInput();
        var expected = fixture.actions.tool(input, "tool");
        assertThat(expected.done()).isTrue();
        var expectedState =
                DurableAgentStateCodec.decode(fixture.actions.frame(expected).agentState(), fixture.request.limits());
        assertThat(expectedState.usage()).isEqualTo(FIRST_USAGE);
        assertThat(expectedState.providerTurns()).isEqualTo(1);
        assertThat(expectedState.toolCalls()).isEqualTo(2);
        assertThat(fixture.store.receipt(input.runId(), "tool", "tool", input.frameRef())).isPresent();
        assertThat(fixture.store.receipt(input.runId(), "tool", "tool:result", input.frameRef())).isPresent();
        var late = fixture.actions(NOW.plusSeconds(3600));
        assertThat(late.tool(input, "tool")).isEqualTo(expected);
        // Simulate loss after the raw observation was confirmed, before the
        // reduced continuation receipt was durably confirmed.
        fixture.store.receipts.remove(input.runId() + "/tool/tool:result");
        assertThat(late.reconcileTool(input, "tool")).isEqualTo(new EffectReconcileOutcome.ConfirmedResult<>(expected));
        assertThat(late.tool(input, "tool")).isEqualTo(expected);
        assertThat(fixture.firstCalls).hasValue(1);
        assertThat(fixture.laterWrites).hasValue(0);
        assertThat(fixture.model.requests()).hasSize(1);
        assertThat(fixture.gateCalls).hasValue(0);
        assertThat(late.frame(expected).agentState()).isEqualTo(fixture.actions.frame(expected).agentState());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptedControlInputContinuesAfterTheCompletionToolWithoutDispatchingTheSkippedTail(boolean steering)
            throws Exception {
        var pendingResult = new CompletableFuture<ToolResult>();
        var contract = new Case("completion with boundary input", ToolResult.success("tool-final"), true, false,
                RunTermination.COMPLETED, "", 2, 0);
        Fixture fixture = new Fixture(contract, false, pendingResult);
        try (var runner = AgentRunners.create(AgentRunnerOptions.builder().finalizationGate(fixture.gate).build())) {
            var handle = runner.start(fixture.agent, fixture.request);
            assertThat(fixture.firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
            AgentMessage input = AgentMessage.user(MessageId.of("boundary-input"), "continue with this input");
            var acknowledgement = steering ? handle.steer(input) : handle.followUp(input);
            assertThat(acknowledgement.toCompletableFuture().get(5, TimeUnit.SECONDS).accepted()).isTrue();
            pendingResult.complete(contract.observed());

            var result = handle.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("model-final");
            assertThat(result.usage()).isEqualTo(TWO_TURN_USAGE);
            assertThat(fixture.firstCalls).hasValue(1);
            assertThat(fixture.laterWrites).hasValue(0);
            assertThat(fixture.gateCalls).hasValue(1);
            assertThat(fixture.model.requests()).hasSize(2);
            assertThat(fixture.model.requests().get(1).messages()).contains(input);
            var tools = result
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.TOOL)
                .toList();
            assertThat(tools).hasSize(2);
            assertThat(tools.get(0).toolResultPayload().orElseThrow().requireTextOnly()).isEqualTo("tool-final");
            assertThat(tools.get(1).toolResult().orElseThrow().errorCode()).isEqualTo("TOOL_BATCH_SKIPPED");
            assertThat(result.messages())
                .noneSatisfy(message -> assertThat(message.metadata())
                    .containsEntry("runtime.output.kind", "tool-completion"));
            AgentTranscript.persisted(result.messages());
            assertThat(handle
                .followUp(AgentMessage.user(MessageId.of("late-input"), "too late"))
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS)
                .accepted())
                .isFalse();
        } finally {
            pendingResult.complete(contract.observed());
        }
    }

    @Test
    void completionKeepsItsExplicitBoundaryWithoutModelFinalizationOrAnotherProviderBudget() {
        var contract =
                new Case("completion", ToolResult.success("not-json"), true, false, RunTermination.COMPLETED, "", 1, 0);
        Fixture local = new Fixture(contract, true);
        try (var runner = AgentRunners.create(AgentRunnerOptions.builder().finalizationGate(local.gate).build())) {
            var result = runner.run(local.agent, local.request);
            assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.structuredOutput()).isEmpty();
            assertThat(local.gateCalls).hasValue(0);
            Fixture durable = new Fixture(contract, true);
            var frame = durable.run();
            assertThat(frame.outcome().termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(frame.outcome().structuredOutput()).isEmpty();
            assertThat(durable.gateCalls).hasValue(0);
            assertThat(durable.model.requests()).hasSize(1);
        }
    }

    @Test
    void selectedStopKeepsCompletionToolOutcomeWithoutAdoptingItsFinalOrReexecutingWinner() {
        var contract = new Case("selected completion", ToolResult.success("original-tool-final"), true, false,
                RunTermination.COMPLETED, "", 1, 0);
        Fixture fixture = new Fixture(contract, false);
        var input = fixture.toolInput();
        var selections = new AtomicInteger();
        var actions = fixture.actions(NOW, stopSelector(fixture, "tool", selections, null));
        var stopped = actions.tool(input, "selected-completion");
        assertThat(stopped.route()).isEqualTo("DONE");
        var frame = actions.frame(stopped);
        assertThat(frame.outcome().termination()).isEqualTo(RunTermination.REJECTED);
        assertThat(frame.outcome().reasonCode()).isEqualTo("release.execution-revoked");
        var state = DurableAgentStateCodec.decode(frame.agentState(), fixture.request.limits());
        assertThat(state.usage()).isEqualTo(FIRST_USAGE);
        assertThat(state.messages()).noneMatch(message -> "tool-completion".equals(message.metadata().get("runtime.output.kind")));
        var results = state.messages().stream().filter(message -> message.role() == MessageRole.TOOL).toList();
        assertThat(results).hasSize(2);
        assertThat(results.get(0).toolResultPayload().orElseThrow()).isEqualTo(contract.observed().payload());
        assertThat(results.get(0).toolResult().orElseThrow().outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(results.get(1).toolResult().orElseThrow().errorCode()).isEqualTo("TOOL_BATCH_SKIPPED");
        AgentTranscript.persisted(state.messages());
        String observedRef = fixture.store.receipt(input.runId(), "selected-completion", "tool", input.frameRef()).orElseThrow();
        var observed = new EvidenceDocuments(fixture.store).read(observedRef, DurableAgentProcessActions.Observation.class);
        assertThat(AgentObservationCodec.decodeToolResult(observed.frame().currentToolResult())).isEqualTo(contract.observed());
        byte[] originalObservation = fixture.store.get(observedRef);
        String resultRef = fixture.store.receipt(input.runId(), "selected-completion", "tool:result", input.frameRef()).orElseThrow();
        assertThat(fixture.actions(NOW.plusSeconds(3600), stopSelector(fixture, "tool", selections, null))
                .tool(input, "selected-completion")).isEqualTo(stopped);
        assertThat(fixture.store.get(observedRef)).isEqualTo(originalObservation);
        assertThat(fixture.store.receipt(input.runId(), "selected-completion", "tool:result", input.frameRef())).contains(resultRef);
        assertThat(selections).hasValue(1);
        assertThat(fixture.firstCalls).hasValue(1);
        assertThat(fixture.laterWrites).hasValue(0);
        assertThat(fixture.model.requests()).hasSize(1);
        assertThat(fixture.gateCalls).hasValue(0);
    }

    @Test
    void selectedStopAfterAsyncFinalizationPreservesAcceptAndUsageWithoutLateFinalOrReselection() throws Exception {
        var gateResult = new CompletableFuture<FinalizationDecision>();
        var contract = new Case("async selected finalization", ToolResult.success("original-write-result"), false, false,
                RunTermination.COMPLETED, "", 2, 1);
        Fixture fixture = new Fixture(contract, false, CompletableFuture.completedFuture(contract.observed()), gateResult);
        var input = fixture.toolInput();
        input = fixture.actions.tool(input, "first");
        input = fixture.actions.tool(input, "later");
        input = fixture.actions.materialize(input, "next-materialize");
        final var providerInput = input;
        final var pending = fixture.actions.provider(providerInput, "next-provider");
        assertThat(pending.route()).isEqualTo("FINALIZATION");
        var selections = new AtomicInteger();
        var revoked = new AtomicBoolean();
        var managed = stopSelector(fixture, "finalization", selections, revoked);
        var actions = fixture.actions(NOW, managed);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var resolving = executor.submit(() -> actions.finalization(pending, "selected-finalization"));
            assertThat(fixture.gateStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(resolving.isDone()).isFalse();
            revoked.set(true);
            gateResult.complete(FinalizationDecision.accept());
            var stopped = resolving.get(5, TimeUnit.SECONDS);
            assertThat(stopped.route()).isEqualTo("DONE");
            var frame = actions.frame(stopped);
            assertThat(frame.outcome().termination()).isEqualTo(RunTermination.REJECTED);
            assertThat(frame.outcome().reasonCode()).isEqualTo("release.execution-revoked");
            var state = DurableAgentStateCodec.decode(frame.agentState(), fixture.request.limits());
            assertThat(state.usage()).isEqualTo(TWO_TURN_USAGE);
            assertThat(state.messages()).noneMatch(message -> message.id().equals(MessageId.of("final")));
            AgentTranscript.persisted(state.messages());
            String observedRef = fixture.store.receipt(pending.runId(), "selected-finalization", "finalization", pending.frameRef()).orElseThrow();
            var observed = new EvidenceDocuments(fixture.store).read(observedRef, DurableAgentProcessActions.Observation.class);
            assertThat(observed.frame().finalizationDecision()).containsEntry("outcome", "ACCEPT");
            assertThat(observed.frame().finalizationCandidate()).isNotEmpty();
            var candidate = DurableAgentStateCodec.decode(AgentObservationCodec.map(
                    observed.frame().finalizationCandidate().get("candidateState"), "candidateState"), fixture.request.limits());
            assertThat(candidate.messages().get(candidate.messages().size() - 1).requireTextOnly()).isEqualTo("model-final");
            assertThat(candidate.usage()).isEqualTo(TWO_TURN_USAGE);
            String providerRef = fixture.store.receipt(providerInput.runId(), "next-provider", "provider", providerInput.frameRef()).orElseThrow();
            var providerObservation = new EvidenceDocuments(fixture.store).read(providerRef, DurableAgentProcessActions.Observation.class);
            var originalResponse = AgentObservationCodec.decodeResponse(providerObservation.frame().providerResponse(), "originalResponse");
            assertThat(originalResponse.message().requireTextOnly()).isEqualTo("model-final");
            assertThat(originalResponse.usage()).isEqualTo(SECOND_USAGE);
            byte[] originalObservation = fixture.store.get(observedRef);
            String resultRef = fixture.store.receipt(pending.runId(), "selected-finalization", "finalization:result", pending.frameRef()).orElseThrow();
            revoked.set(false); // Original selection wins even if a later selector would permit execution.
            assertThat(fixture.actions(NOW.plusSeconds(3600), managed).finalization(pending, "selected-finalization")).isEqualTo(stopped);
            assertThat(fixture.store.get(observedRef)).isEqualTo(originalObservation);
            assertThat(fixture.store.receipt(pending.runId(), "selected-finalization", "finalization:result", pending.frameRef())).contains(resultRef);
            assertThat(selections).hasValue(1);
            assertThat(fixture.gateCalls).hasValue(1);
            assertThat(fixture.firstCalls).hasValue(1);
            assertThat(fixture.laterWrites).hasValue(1);
            assertThat(fixture.model.requests()).hasSize(2);
        } finally {
            gateResult.complete(FinalizationDecision.accept());
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static DurableAgentManagedRuntime stopSelector(Fixture fixture, String operation,
            AtomicInteger selections, AtomicBoolean revoked) {
        return new DurableAgentManagedRuntime() {
            @Override public boolean resultSelectionEnabled(DurableAgentFrame originalInput) { return true; }
            @Override public Optional<String> selectResult(ResultSelection selection) {
                assertThat(selections.incrementAndGet()).isEqualTo(1);
                assertThat(selection.operation()).isEqualTo(operation);
                if (revoked != null) assertThat(revoked).isTrue();
                assertThat(selection.observationRef()).isEqualTo(fixture.store.receipt(selection.input().runId(),
                        selection.effectId(), operation, selection.input().frameRef()).orElseThrow());
                String stopped = selection.stopRefs().get("release.execution-revoked");
                fixture.store.confirm(selection.input().runId(), selection.effectId(), operation + ":result",
                        selection.input().frameRef(), stopped);
                return Optional.of(stopped);
            }
        };
    }

    @Test
    void resourceBearingUnknownRemainsAnUnknownEffectAndManualRecoveryDoesNotRedispatch() {
        var observed = ToolResult.of(ToolResult.Outcome.UNKNOWN, ToolResult.Disposition.STOP, resourcePayload(),
                "UNKNOWN_WRITE", Map.of());
        Fixture fixture = new Fixture(new Case("unknown", observed, true, false, RunTermination.TOOL_OUTCOME_UNKNOWN,
                        "UNKNOWN_WRITE", 1, 0), false);
        var input = fixture.toolInput();
        assertThatThrownBy(() -> fixture.actions.tool(input, "tool"))
            .isInstanceOfSatisfying(ToolExecutionException.class, failure -> {
                assertThat(failure.kind()).isEqualTo(ToolFailureKind.UNKNOWN);
                assertThat(failure.errorCode()).isEqualTo("UNKNOWN_WRITE");
                assertThat(failure.getMessage()).isEqualTo("Observed result");
            });
        assertThat(fixture.store.receipt(input.runId(), "tool", "tool", input.frameRef())).isEmpty();
        assertThat(fixture.actions.reconcileTool(input, "tool")).isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
        assertThat(fixture.firstCalls).hasValue(1);
        assertThat(fixture.laterWrites).hasValue(0);
    }

    static Stream<Case> terminalCases() {
        return cases().filter(contract -> contract.providerCalls() == 1);
    }

    static Stream<Case> cases() {
        return Stream.of(new Case("text completion", ToolResult.success("finished"), true, false,
                        RunTermination.COMPLETED, "", 1, 0),
                new Case("empty completion", ToolResult.success(""), true, false, RunTermination.COMPLETED, "", 1, 0),
                new Case("structured completion with text parts",
                        ToolResult.of(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE,
                                ToolResultPayload.of(List.of(new ToolResultPayload.Text("first "),
                                                new ToolResultPayload.Text("second")), Optional.of("{\"id\":1}")), "",
                                Map.of()), true, true, RunTermination.COMPLETED, "", 1, 0),
                new Case("successful STOP",
                        new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.STOP, "stop", "", Map.of()),
                        true, false, RunTermination.TOOL_FAILURE, "TOOL_STOPPED", 1, 0),
                new Case("empty STOP", ToolResult.terminalFailure("STOP", ""), true, false, RunTermination.TOOL_FAILURE,
                        "STOP", 1, 0),
                new Case("blank STOP", ToolResult.terminalFailure("STOP", " \n"), true, false,
                        RunTermination.TOOL_FAILURE, "STOP", 1, 0),
                new Case("long STOP", ToolResult.terminalFailure("STOP", "x".repeat(2049)), true, false,
                        RunTermination.TOOL_FAILURE, "STOP", 1, 0),
                new Case("resource STOP",
                        ToolResult.of(ToolResult.Outcome.KNOWN_FAILURE, ToolResult.Disposition.STOP, resourcePayload(),
                                "STOP", Map.of()), true, false, RunTermination.TOOL_FAILURE, "STOP", 1, 0),
                new Case("resource completion",
                        ToolResult.of(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, resourcePayload(),
                                "", Map.of()), true, false, RunTermination.TOOL_FAILURE, "TOOL_COMPLETION_NON_TEXT", 1,
                        0),
                new Case("output rejected", ToolResult.successJson("{\"wrong\":true}"), true, true,
                        RunTermination.TOOL_FAILURE, "TOOL_OUTPUT_INVALID", 1, 0),
                new Case("known failure continues", ToolResult.failure("FAILED", "known"), true, false,
                        RunTermination.COMPLETED, "", 2, 0),
                new Case("ordinary success continues", ToolResult.success("ordinary"), false, false,
                        RunTermination.COMPLETED, "", 2, 1));
    }

    private static ToolResultPayload resourcePayload() {
        return ToolResultPayload.of(List.of(new ToolResultPayload.Text("Observed result"),
                        new ToolResultPayload.Resource(ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 3}))),
                Optional.empty());
    }

    private record Case(String name, ToolResult observed, boolean completesRun, boolean toolSchema,
            RunTermination termination, String reasonCode, int providerCalls, int laterWrites) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static final class Fixture {
        final AtomicInteger firstCalls = new AtomicInteger();
        final AtomicInteger laterWrites = new AtomicInteger();
        final AtomicInteger gateCalls = new AtomicInteger();
        final CountDownLatch firstStarted = new CountDownLatch(1);
        final CountDownLatch gateStarted = new CountDownLatch(1);
        final TestEvidenceStore store = new TestEvidenceStore();
        final ScriptedModel model;
        final Agent agent;
        final AgentRequest request;
        final FinalizationGate gate;
        final DurableAgentDeployment deployment;
        final DurableAgentProcessActions actions;

        Fixture(Case contract, boolean rejectModelFinalization) {
            this(contract, rejectModelFinalization, CompletableFuture.completedFuture(contract.observed()));
        }

        Fixture(Case contract, boolean rejectModelFinalization, CompletableFuture<ToolResult> firstResult) {
            this(contract, rejectModelFinalization, firstResult, null);
        }

        Fixture(Case contract, boolean rejectModelFinalization, CompletableFuture<ToolResult> firstResult,
                CompletableFuture<FinalizationDecision> pendingGate) {
            Tool.Builder builder = Tool
                .builder("first")
                .description("Produces the exact observed result")
                .effect(EffectKind.WRITE)
                .handler((invocation, context) -> {
                    firstCalls.incrementAndGet();
                    firstStarted.countDown();
                    return firstResult;
                });
            if (contract.completesRun()) {
                builder.completesRun();
            }
            if (contract.toolSchema()) {
                builder.outputSchema("{\"type\":\"object\",\"required\":[\"id\"]}");
            }
            Tool first = builder.build();
            Tool later = Tool
                .builder("later")
                .description("Later write")
                .effect(EffectKind.WRITE)
                .synchronous((invocation, context) -> {
                    laterWrites.incrementAndGet();
                    return ToolResult.success("later");
                })
                .build();
            model = new ScriptedModel("model", new ModelCapabilities(true, true))
                .enqueue(
                        new ModelResponse(AgentMessage.assistant(MessageId.of("tools"), "",
                                        List.of(new ToolCall(ToolCallId.of("first-call"), "first", "{}"),
                                                new ToolCall(ToolCallId.of("later-call"), "later", "{}"))),
                                Optional.empty(), ModelResponseStatus.COMPLETE, "tool_calls", FIRST_USAGE, Map.of()))
                .enqueue(
                        new ModelResponse(AgentMessage.assistant(MessageId.of("final"), "model-final", List.of()),
                                Optional.empty(), ModelResponseStatus.COMPLETE, "stop", SECOND_USAGE, Map.of()));
            Agent.Builder definition = Agent
                .builder()
                .id("tool-results")
                .version("1")
                .instructions("Follow the result")
                .model(model)
                .tool(first)
                .tool(later);
            if (rejectModelFinalization) {
                definition.outputSchema("Final", "{\"type\":\"object\",\"required\":[\"id\"]}");
            }
            agent = definition.build();
            request = new AgentRequest(List.of(AgentMessage.user(MessageId.of("input"), "start")), Map.of(),
                    RunLimits.defaults().toBuilder().maxProviderTurns(contract.providerCalls()).build());
            gate = context -> {
                gateCalls.incrementAndGet();
                gateStarted.countDown();
                if (pendingGate != null) return pendingGate;
                return CompletableFuture.completedFuture(
                        rejectModelFinalization
                        ? FinalizationDecision.reject("REJECT", "Model finalization is rejected")
                        : FinalizationDecision.accept());
            };
            var source = ContributionIdentity.of("harness.agent:tool-results", "1");
            var bindings = List.of(DurableToolBinding.manual(new ResolvedTool(source, first), "b".repeat(64), (
                                                                                                                      invocation,
                                                                                                                      context
                                                                                                              ) -> {
                        firstCalls.incrementAndGet();
                        return contract.observed();
                    }),
                    DurableToolBinding.manual(new ResolvedTool(source, later), "d".repeat(64), (invocation, context) -> {
                        laterWrites.incrementAndGet();
                        return ToolResult.success("later");
                    }));
            deployment = new DurableAgentDeployment(agent, AgentHarness.builder().clock(CLOCK).build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), bindings,
                    new DurableAgentHostPolicy(Optional.empty(), Optional.of(gate), "c".repeat(64)));
            actions = actions(NOW);
        }

        DurableAgentProcessActions actions(Instant time) {
            return actions(time, DurableAgentManagedRuntime.PREVIEW);
        }

        DurableAgentProcessActions actions(Instant time, DurableAgentManagedRuntime managed) {
            return new DurableAgentProcessActions(digest -> Optional.of(deployment), store,
                    Clock.fixed(time, ZoneOffset.UTC), managed);
        }

        DurableAgentContinuation toolInput() {
            var initial = actions.initial(DurableAgentProcess.initialFrame(deployment, request,
                    RunId.of("00000000-0000-0000-0000-000000000001"), NOW));
            var input = actions.provider(actions.materialize(initial, "materialize"), "provider");
            // The fixture proposes exactly two calls; admission must finish within that batch.
            for (int index = 0; index < 2 && input.route().equals("ADMISSION"); index++) {
                input = actions.admission(input, "admission-" + index);
            }
            if (input.route().equals("ADMISSION")) {
                throw new AssertionError("Admission did not finish within the two-call fixture batch");
            }
            assertThat(input.route()).isEqualTo("TOOL");
            return input;
        }

        DurableAgentFrame run() {
            var current = toolInput();
            for (int index = 0; index < 20 && !current.done(); index++) {
                current = switch (current.route()) {
                    case "TOOL" -> actions.tool(current, "tool-" + index);
                    case "STEP" -> actions.materialize(current, "materialize-" + index);
                    case "PROVIDER" -> actions.provider(current, "provider-" + index);
                    case "FINALIZATION" -> actions.finalization(current, "finalization-" + index);
                    default -> throw new AssertionError("Unexpected route: " + current.route());
                };
            }
            assertThat(current.done()).isTrue();
            return actions.frame(current);
        }
    }
}
