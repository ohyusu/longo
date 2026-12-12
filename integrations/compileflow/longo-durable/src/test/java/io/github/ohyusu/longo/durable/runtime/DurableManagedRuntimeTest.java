package io.github.ohyusu.longo.durable.runtime;

import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.protocol.DurableAgentStateCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;

import static io.github.ohyusu.longo.durable.runtime.NativeWaitTestSupport.effectId;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class DurableManagedRuntimeTest {
    private static final Instant NOW = Instant.parse("2026-10-25T00:00:00Z");

    @Test
    void dispatchHookReceivesTheOriginalFrameAndExactInvocationAndCachedReadDoesNotReenter() {
        Fixture f = new Fixture(EffectKind.READ_ONLY);
        var actions = f.actions();
        var pending = actions.admission(actions.provider(actions.materialize(f.initial(actions), "materialize"),
                "provider"), "admit");
        var result = actions.tool(pending, "tool");
        assertThat(f.dispatchedFrames).hasSize(1);
        var frame = f.dispatchedFrames.get(0);
        assertThat(frame.agentRunId()).isEqualTo(pending.runId());
        assertThat(f.dispatchedInvocations.get(0).runId().value()).isEqualTo(frame.agentRunId());
        var call = io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec.decodeToolCall(frame.currentToolCall());
        assertThat(f.dispatchedInvocations.get(0).callId()).isEqualTo(call.id());
        assertThat(f.dispatchedInvocations.get(0).input()).isEqualTo(call.input());
        assertThat(f.dispatchedInvocations.get(0).toolName()).isEqualTo(call.toolName());
        assertThat(io.github.ohyusu.longo.durable.protocol.DurableStepEvidence.decode(frame.currentStep())
                .findTool(call.toolName())).isPresent();
        assertThat(actions.tool(pending, "tool")).isEqualTo(result);
        assertThat(f.dispatchedFrames).hasSize(1);
        assertThat(f.executed).containsExactly("read");
    }

    @Test
    void currentBindingGateProtectsProviderAfterMaterializationReplayWithoutChangingConfirmedResults() {
        Fixture f = new Fixture();
        var actions = f.actions();
        var input = f.initial(actions);
        var provider = actions.materialize(input, "materialize");
        f.failExternalGate = true;
        assertThat(f.actions().materialize(input, "materialize")).isEqualTo(provider);
        assertThatThrownBy(() -> f.actions().provider(provider, "provider")).hasMessage(
                "current registered binding changed");
        assertThat(f.model.requests()).isEmpty();
        assertThat(f.store.receipt(provider.runId(), "provider", "provider", provider.frameRef())).isEmpty();
        f.failExternalGate = false;
        var accepted = f.actions().provider(provider, "provider");
        assertThat(f.model.requests()).hasSize(1);
        f.failExternalGate = true;
        assertThat(f.actions().provider(provider, "provider")).isEqualTo(accepted);
        assertThat(f.model.requests()).hasSize(1);
        assertThat(f.externalChecks).isEqualTo(2);
        assertThat(f.runtimeCaptures).isOne();
    }

    @Test
    void changedRegisteredBindingBlocksBothReadAndWriteAdapterEntryWithoutInventingAReceipt() {
        for (EffectKind kind : List.of(EffectKind.READ_ONLY, EffectKind.WRITE)) {
            Fixture f = new Fixture(kind);
            var actions = f.actions();
            var pending = actions.admission(actions.provider(actions.materialize(f.initial(actions), "materialize"),
                            "provider"), "admit");
            var tool = kind == EffectKind.WRITE
                    ? NativeWaitTestSupport.approval(actions, pending, "APPROVED", "B", "exact",
                            WaitOutcome.COMPLETED, "approval")
                    : pending;
            assertThat(tool.route()).isEqualTo("TOOL");
            f.failExternalGate = true;
            assertThatThrownBy(() -> f.actions().tool(tool, "tool")).hasMessage("current registered binding changed");
            assertThat(f.executed).isEmpty();
            assertThat(f.store.receipt(tool.runId(), "tool", "tool", tool.frameRef())).isEmpty();
            f.failExternalGate = false;
            var result = f.actions().tool(tool, "tool");
            assertThat(f.executed).hasSize(1);
            f.failExternalGate = true;
            assertThat(f.actions().tool(tool, "tool")).isEqualTo(result);
            assertThat(f.executed).hasSize(1);
        }
    }

    @Test
    void failedRuntimeCaptureCannotPublishMaterializationOrAContinuation() {
        Fixture f = new Fixture();
        f.failRuntimeCapture = true;
        var actions = f.actions();
        var input = f.initial(actions);
        assertThatThrownBy(() -> actions.materialize(input, "materialize")).hasMessage("runtime capture unavailable");
        assertThat(f.store.receipt(input.runId(), "materialize", "materialize", input.frameRef())).isEmpty();
        assertThat(f.store.receipt(input.runId(), "materialize", "materialize:result", input.frameRef())).isEmpty();
        assertThat(f.runtimeCaptures).isOne();
        assertThat(f.runtimeVerifications).isEmpty();
    }

    @Test
    void runtimeVerificationUsesOriginalReceiptEvenAfterCachedResultAndDoesNotRecapture() {
        Fixture f = new Fixture();
        f.failRuntimeVerification = true;
        var actions = f.actions();
        var input = f.initial(actions);
        assertThatThrownBy(() -> actions.materialize(input, "materialize")).hasMessage(
                "runtime verification unavailable");
        String original = f.store.receipt(input.runId(), "materialize", "materialize", input.frameRef()).orElseThrow();
        assertThat(f.store.receipt(input.runId(), "materialize", "materialize:result", input.frameRef())).isEmpty();
        f.failRuntimeVerification = false;
        var resumed = f.actions().materialize(input, "materialize");
        assertThat(resumed.route()).isEqualTo("PROVIDER");
        assertThat(f.actions().reconcileMaterialize(input, "materialize"))
            .isInstanceOf(EffectReconcileOutcome.ConfirmedResult.class);
        f.failRuntimeVerification = true;
        assertThatThrownBy(() -> f.actions().materialize(input, "materialize")).hasMessage(
                "runtime verification unavailable");
        assertThatThrownBy(() -> f.actions().reconcileMaterialize(input, "materialize"))
            .hasMessage("runtime verification unavailable");
        assertThat(f.runtimeCaptures).isOne();
        assertThat(f.runtimeVerifications).hasSize(5).containsOnly("sha256:" + original);
        assertThat(f.runtimeObservationTimes).containsOnly(NOW);
    }

    @Test
    void receiptConflictDoesNotReduceTheLocalLoserOrCaptureAgainOnReconciliation() {
        Fixture f = new Fixture();
        f.publishCompetingRuntimeReceipt = true;
        var actions = f.actions();
        var input = f.initial(actions);
        assertThatThrownBy(() -> actions.materialize(input, "materialize")).hasMessage("Conflicting receipt");
        String winner = f.store.receipt(input.runId(), "materialize", "materialize", input.frameRef()).orElseThrow();
        assertThat(f.store.receipt(input.runId(), "materialize", "materialize:result", input.frameRef())).isEmpty();
        assertThat(f.runtimeVerifications).isEmpty();
        f.publishCompetingRuntimeReceipt = false;
        var restored = f.actions().materialize(input, "materialize");
        assertThat(restored.route()).isEqualTo("PROVIDER");
        assertThat(f.runtimeCaptures).isOne();
        assertThat(f.runtimeVerifications).containsExactly("sha256:" + winner);
        assertThat(f.runtimeObservationTimes).containsExactly(NOW.minusSeconds(1));
    }

    @Test
    void oldPreviewObservationRemainsReadableButStrongReplayCannotInventItsRuntime() {
        Fixture f = new Fixture();
        var preview = new DurableAgentProcessActions(digest -> Optional.of(f.deployment), f.store,
                Clock.fixed(NOW, ZoneOffset.UTC), DurableAgentManagedRuntime.PREVIEW);
        var input = f.initial(preview);
        var result = preview.materialize(input, "materialize");
        String current = f.store.receipt(input.runId(), "materialize", "materialize", input.frameRef()).orElseThrow();
        EvidenceDocuments documents = new EvidenceDocuments(f.store);
        var observation = documents.read(current, DurableAgentProcessActions.Observation.class);
        String old =
                documents.save(Map.of("frame", observation.frame(), "observedAt", observation.observedAt()));
        f.store.receipts.put(input.runId() + "/materialize/materialize",
                new TestEvidenceStore.Receipt(input.frameRef(), old));
        assertThat(documents.read(old, DurableAgentProcessActions.Observation.class).materializationRuntimeRef()).isNull();
        assertThat(preview.materialize(input, "materialize")).isEqualTo(result);
        assertThatThrownBy(() -> f.actions().materialize(input, "materialize")).hasMessage(
                "original runtime evidence missing");
        assertThat(f.runtimeCaptures).isZero();
        assertThat(f.store.receipt(input.runId(), "materialize", "materialize", input.frameRef())).contains(old);
    }

    @Test
    void adoptionMustSucceedBeforeReductionAndCannotBeBypassedByCachedResult() {
        Fixture f = new Fixture();
        var actions = f.actions();
        var pending = f.firstApproval(actions);
        String originalFrame = pending.frameRef();
        f.failAdoption = true;
        var nativeMetadata =
                WaitOutcome.COMPLETED;
        assertThatThrownBy(() -> NativeWaitTestSupport.approval(actions, pending, "APPROVED", "B", "exact", nativeMetadata, "approval"))
            .hasMessage("adoption registry unavailable");
        assertThat(f.executed).isEmpty();
        assertThat(f.store.receipt(pending.runId(), effectId("approval"), "approval:result", originalFrame)).isEmpty();
        String originalReceipt = f.store.receipt(pending.runId(), effectId("approval"), "approval", originalFrame).orElseThrow();
        f.failAdoption = false;
        var admitted = NativeWaitTestSupport.approval(f.actions(), pending, "REJECTED", "impostor", "changed", null, "approval");
        assertThat(admitted.route()).isEqualTo("TOOL");
        assertThat(f.nativeRefs).containsOnly(originalReceipt);
        assertThat(f.adoptedActors).containsOnly("B");
        var cached = NativeWaitTestSupport.approval(f.actions(), pending, "REJECTED", "impostor", "changed", null, "approval");
        assertThat(cached).isEqualTo(admitted);
        assertThat(f.nativeRefs).hasSize(3);
        actions.tool(admitted, "tool");
        assertThat(f.executed).containsExactly("sha256:" + "1".repeat(64));
        assertThat(actions.frame(pending).interactionCreatedCount()).isOne();
    }

    @Test
    void ninthInteractionIsRejectedBeforeWaitAndNewStepsDropOldPreparedCalls() {
        Fixture f = new Fixture();
        var actions = f.actions();
        var continuation = f.initial(actions);
        for (int ordinal = 1; ordinal <= 9; ordinal++) {
            var provider = actions.materialize(continuation, "materialize-" + ordinal);
            if (ordinal > 1) {
                assertThat(actions.frame(provider).preparedCall("call-" + (ordinal - 1))).isEmpty();
            }
            var admission = actions.provider(provider, "provider-" + ordinal);
            var pending = actions.admission(admission, "prepare-" + ordinal);
            assertThat(actions.admission(admission, "prepare-" + ordinal)).isEqualTo(pending);
            if (ordinal == 9) {
                assertThat(pending.done()).isTrue();
                assertThat(actions.frame(pending).outcome().reasonCode()).isEqualTo("interaction.limit");
                assertThat(actions.frame(pending).interactionCreatedCount()).isEqualTo(8);
                break;
            }
            assertThat(pending.interaction()).containsEntry("interactionOrdinal", Integer.toString(ordinal));
            assertThat(pending.interaction()).containsEntry("preparedCallRef",
                    "sha256:" + Integer.toHexString(ordinal).repeat(64));
            var admitted = NativeWaitTestSupport.approval(actions, pending, "APPROVED", "B", "exact",
                    WaitOutcome.COMPLETED, "approve-" + ordinal);
            continuation = actions.tool(admitted, "tool-" + ordinal);
            assertThat(continuation.route()).isEqualTo("STEP");
        }
        assertThat(f.preparations).hasSize(8);
        assertThat(f.executed).hasSize(8).doesNotHaveDuplicates();
    }

    @Test
    void preparationFailureCreatesNoApprovalContinuationOrObservationReceipt() {
        Fixture f = new Fixture();
        f.failPreparation = true;
        var actions = f.actions();
        var provider = actions.materialize(f.initial(actions), "materialize");
        var admission = actions.provider(provider, "provider");
        assertThatThrownBy(() -> actions.admission(admission, "prepare")).hasMessage("prepared material unavailable");
        assertThat(f.store.receipt(admission.runId(), "prepare", "admission", admission.frameRef())).isEmpty();
        assertThat(f.executed).isEmpty();
    }

    @Test
    void knownPreparationRefusalsCommitReplayableRejectionsWithoutWaitOrDispatch() {
        for (var reason : DurableAgentManagedRuntime.PreparationRejected.Reason.values()) {
            Fixture f = new Fixture();
            f.preparationRejection = reason;
            var actions = f.actions();
            var provider = actions.materialize(f.initial(actions), "materialize");
            var admission = actions.provider(provider, "provider");
            var rejected = actions.admission(admission, "prepare");
            var closed = actions.frame(rejected);
            assertThat(rejected.done()).isTrue();
            assertThat(rejected.interaction()).isEmpty();
            assertThat(closed.outcome().termination()).isEqualTo(RunTermination.REJECTED);
            String code = switch (reason) {
                case INVALID_REQUEST -> "tool-preparation.invalid-request";
                case DENIED -> "tool-preparation.denied";
                case CONFLICT -> "tool-preparation.conflict";
            };
            assertThat(closed.outcome().reasonCode()).isEqualTo(code);
            assertThat(closed.interactionCreatedCount()).isZero();
            assertThat(closed.toolApprovalRequest()).isEmpty();
            assertThat(closed.preparedCall("call-1")).isEmpty();
            var state =
                    DurableAgentStateCodec.decode(closed.agentState(),
                            AgentRunLimitsCodec.decode(closed.runLimits()));
            var result = state.messages().get(state.messages().size() - 1).toolResult().orElseThrow();
            assertThat(result.errorCode()).isEqualTo(code);
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
            assertThat(f.store.receipt(admission.runId(), "prepare", "admission", admission.frameRef())).isPresent();
            f.preparationRejection = null;
            assertThat(f.actions().admission(admission, "prepare")).isEqualTo(rejected);
            assertThat(f.preparationAttempts).isOne();
            assertThat(f.preparations).isEmpty();
            assertThat(f.executed).isEmpty();
            assertThat(f.nativeRefs).isEmpty();
        }
    }

    @Test
    void refusalTypeFromOutsidePreparationCannotBeReducedToKnownAdmission() {
        Fixture f = new Fixture();
        f.throwRefusalFromGate = true;
        var actions = f.actions();
        var admission = actions.provider(actions.materialize(f.initial(actions), "materialize"), "provider");
        assertThatThrownBy(() -> actions.admission(admission, "prepare"))
            .isInstanceOf(DurableAgentManagedRuntime.PreparationRejected.class);
        assertThat(f.store.receipt(admission.runId(), "prepare", "admission", admission.frameRef())).isEmpty();
        assertThat(f.preparationAttempts).isZero();
        assertThat(f.executed).isEmpty();
    }

    private static final class Fixture implements DurableAgentManagedRuntime {
        final TestEvidenceStore store = new TestEvidenceStore();
        final List<String> preparations = new ArrayList<>();
        final List<String> executed = new ArrayList<>();
        final List<DurableAgentFrame> dispatchedFrames = new ArrayList<>();
        final List<ToolInvocation> dispatchedInvocations = new ArrayList<>();
        final List<String> nativeRefs = new ArrayList<>();
        final List<String> adoptedActors = new ArrayList<>();
        final DurableAgentDeployment deployment;
        final ScriptedModel model;
        boolean failExternalGate;
        int externalChecks;
        boolean failAdoption;
        boolean failPreparation;
        PreparationRejected.Reason preparationRejection;
        boolean throwRefusalFromGate;
        int preparationAttempts;
        int runtimeCaptures;
        boolean failRuntimeCapture;
        boolean failRuntimeVerification;
        boolean publishCompetingRuntimeReceipt;
        final List<String> runtimeVerifications = new ArrayList<>();
        final List<Instant> runtimeObservationTimes = new ArrayList<>();

        Fixture() {
            this(EffectKind.WRITE);
        }

        Fixture(EffectKind kind) {
            Tool tool = Tool
                .builder("refund")
                .description("Exact refund")
                .effect(kind)
                .synchronous((invocation, context) -> ToolResult.success("unused"))
                .build();
            model = new ScriptedModel("model");
            for (int i = 1; i <= 9; i++) {
                model.enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("batch-" + i), "",
                        List.of(new ToolCall(ToolCallId.of("call-" + i), "refund", "{}")))));
            }
            var agent =
                    Agent
                .builder()
                .id("managed")
                .version("1")
                .instructions("Exact tools")
                .model(model)
                .tool(tool)
                .build();
            var toolBinding = DurableToolBinding.manual(new ResolvedTool(ContributionIdentity.of("harness.agent:"
                            + agent.id().value(), agent.version()), tool), "b".repeat(64), (invocation, context) -> {
                executed.add(context.preparedCallRef().orElse("read"));
                return ToolResult.success("recorded");
            });
            deployment = new DurableAgentDeployment(agent,
                    AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(toolBinding),
                    new DurableAgentHostPolicy(Optional.of(context -> {
                        if (throwRefusalFromGate) {
                            throw new PreparationRejected(PreparationRejected.Reason.DENIED);
                        }
                        return CompletableFuture.completedFuture(
                                kind == EffectKind.READ_ONLY
                                ? DurableToolAdmissionDecision.accept()
                                : DurableToolAdmissionDecision.requireApproval("refund.approval", "Review exact refund",
                                        "refund"));
                    }), Optional.empty(), "c".repeat(64)));
        }

        DurableAgentProcessActions actions() {
            return new DurableAgentProcessActions(digest -> Optional.of(deployment), store,
                    Clock.fixed(NOW, ZoneOffset.UTC), this);
        }

        DurableAgentContinuation initial(DurableAgentProcessActions actions) {
            return actions.initial(DurableAgentProcess.initialFrame(deployment, AgentRequest.text("refund"),
                    RunId.of(UUID.randomUUID().toString()), NOW));
        }

        DurableAgentContinuation firstApproval(DurableAgentProcessActions actions) {
            return actions.admission(actions.provider(actions.materialize(initial(actions), "materialize"), "provider"),
                    "prepare");
        }

        @Override
        public void beforeExternalInvocation(DurableAgentFrame frame, DurableEffectContext actual) {
            externalChecks++;
            if (failExternalGate) {
                throw new IllegalStateException("current registered binding changed");
            }
        }

        @Override public ToolResult dispatchTool(DurableAgentFrame frame, DurableToolBinding binding,
                ToolInvocation invocation, DurableEffectContext context) {
            dispatchedFrames.add(frame); dispatchedInvocations.add(invocation);
            return DurableAgentManagedRuntime.super.dispatchTool(frame, binding, invocation, context);
        }

        @Override
        public Optional<String> captureMaterialization(DurableAgentContinuation input, String effectId,
                DurableAgentFrame observed, DurableEffectContext context) {
            runtimeCaptures++;
            if (failRuntimeCapture) {
                throw new IllegalStateException("runtime capture unavailable");
            }
            assertThat(context.effectId()).isEqualTo(effectId);
            if (publishCompetingRuntimeReceipt) {
                String winning = new EvidenceDocuments(store)
                    .save(
                            new DurableAgentProcessActions.Observation(observed, NOW.minusSeconds(1),
                                    "sha256:" + "2".repeat(64)));
                store.confirm(input.runId(), effectId, "materialize", input.frameRef(), winning);
            }
            return Optional.of("sha256:" + "1".repeat(64));
        }

        @Override
        public void verifyMaterialization(DurableAgentContinuation input, String effectId, String ref,
                DurableAgentProcessActions.Observation original) {
            runtimeVerifications.add(ref);
            runtimeObservationTimes.add(original.observedAt());
            assertThat(store.receipt(input.runId(), effectId, "materialize", input.frameRef())).contains(ref.substring(
                    7));
            if (original.materializationRuntimeRef() == null) {
                throw new IllegalStateException("original runtime evidence missing");
            }
            if (failRuntimeVerification) {
                throw new IllegalStateException("runtime verification unavailable");
            }
        }

        @Override
        public boolean requiresApproval(DurableToolBinding binding) {
            return binding.tool().tool().effectKind() == EffectKind.WRITE;
        }

        @Override
        public Optional<String> prepare(DurableAgentFrame pending, DurableToolBinding binding, ToolCall source,
                DurableEffectContext effect) {
            preparationAttempts++;
            if (failPreparation) {
                throw new IllegalStateException("prepared material unavailable");
            }
            if (preparationRejection != null) {
                throw new PreparationRejected(preparationRejection);
            }
            assertThat(pending.preparedCall(source.id().value())).isEmpty();
            String ref = "sha256:" + Integer.toHexString(pending.interactionCreatedCount()).repeat(64);
            preparations.add(ref);
            return Optional.of(ref);
        }

        @Override
        public void adopted(DurableAgentContinuation pending, DurableAgentFrame frame, String effectId,
                String originalRef, DurableAgentProcessActions.ApprovalObservation observation) {
            assertThat(store.receipt(pending.runId(), effectId, "approval", pending.frameRef())).contains(originalRef);
            nativeRefs.add(originalRef);
            adoptedActors.add(observation.decision().actor());
            if (failAdoption) {
                throw new IllegalStateException("adoption registry unavailable");
            }
        }
    }
}
