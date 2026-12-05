package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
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
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionGate;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.validation.DurableScheduleTime;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;

import static io.github.ohyusu.longo.durable.runtime.NativeWaitTestSupport.effectId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ApprovalDeadlineTest {
    private static final Instant NOW = Instant.parse("2026-10-18T00:00:00.000123Z");

    @Test
    void defaultBusinessDeadlineIsFrozenOnceAndCappedByRun() {
        Fixture longRun = new Fixture(Duration.ofDays(2), null);
        var pending = longRun.pending();
        assertThat(pending.interaction().get("deadline"))
            .isEqualTo(NOW.plus(Duration.ofHours(24)).truncatedTo(ChronoUnit.MILLIS).toString());
        assertThat(longRun.actions(NOW.plusSeconds(50)).admission(longRun.admissionInput, "admission")).isEqualTo(
                pending);
        Fixture shortRun = new Fixture(Duration.ofSeconds(2), null);
        assertThat(shortRun.pending().interaction().get("deadline"))
            .isEqualTo(NOW.plusSeconds(2).truncatedTo(ChronoUnit.MILLIS).toString());
    }

    @Test
    void approvalBodyRequiresExactRunFrozenCallAndDeadline() {
        Fixture fixture = new Fixture(Duration.ofMinutes(5), NOW.plusSeconds(30));
        var pending = fixture.pending();
        var deadline = Instant.parse(pending.interaction().get("deadline"));
        var request = fixture
            .actions(NOW.plusSeconds(50))
            .approvalRequest(RunId.of(pending.runId()), pending.interaction().get("requestRef"), deadline);
        assertThat(request.call().toolName()).isEqualTo("write");
        assertThat(request.policy()).isEqualTo("test");
        assertThat(request.expiresAt()).isEqualTo(deadline);
        assertThatThrownBy(() -> fixture
            .actions(NOW)
            .approvalRequest(RunId.of(UUID.randomUUID().toString()), pending.interaction().get("requestRef"), deadline))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("another Run");
        assertThatThrownBy(() -> fixture
            .actions(NOW)
            .approvalRequest(RunId.of(pending.runId()), pending.interaction().get("requestRef"), deadline.plusSeconds(1)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("frozen");
        assertThat(fixture.calls).hasValue(0);
    }

    @Test
    void explicitBusinessDeadlineReplacesDefaultAndNeverExtendsRun() {
        Fixture businessFirst = new Fixture(Duration.ofDays(3), NOW.plus(Duration.ofDays(2)));
        assertThat(businessFirst.pending().interaction().get("deadline"))
            .isEqualTo(NOW.plus(Duration.ofDays(2)).truncatedTo(ChronoUnit.MILLIS).toString());
        Fixture runFirst = new Fixture(Duration.ofSeconds(2), NOW.plusSeconds(10));
        assertThat(runFirst.pending().interaction().get("deadline"))
            .isEqualTo(NOW.plusSeconds(2).truncatedTo(ChronoUnit.MILLIS).toString());
    }


    @ParameterizedTest
    @MethodSource("invalidEffectiveDeadlines")
    void invalidEffectiveApprovalDeadlineRejectsBeforePreparation(Instant businessDeadline) {
        Fixture fixture = new Fixture(Duration.ofSeconds(2), businessDeadline);
        var preparations = new AtomicInteger();
        var managed = recordPreparations(preparations);
        var rejected = fixture.pendingSession(managed);
        var actions = fixture.actions(NOW, managed);
        var frame = actions.frame(rejected);

        assertThat(rejected.route()).isEqualTo("DONE");
        assertThat(frame.outcome().termination()).isEqualTo(RunTermination.HOST_FAILURE);
        assertThat(frame.outcome().reasonCode()).isEqualTo("tool-admission.invalid-deadline");
        assertThat(frame.interactionCreatedCount()).isZero();
        assertThat(frame.toolApprovalRequest()).isEmpty();
        assertThat(frame.preparedCall("call")).isEmpty();
        assertThat(preparations).hasValue(0);
        assertThat(fixture.calls).hasValue(0);
        assertThat(actions.admission(fixture.admissionInput, "admission")).isEqualTo(rejected);
        assertThat(fixture.admissionCalls).hasValue(1);
        assertThat(actions.reconcileAdmission(fixture.admissionInput, "admission"))
                .isInstanceOf(EffectReconcileOutcome.ConfirmedResult.class);
    }

    private static Stream<Instant> invalidEffectiveDeadlines() {
        return Stream.of(Instant.MIN, DurableScheduleTime.MINIMUM.minusMillis(1),
                DurableScheduleTime.MAXIMUM.plusMillis(1), Instant.MAX);
    }

    @Test
    void unboundedBusinessDeadlineIsCappedByFiniteRunBeforeValidation() {
        Fixture fixture = new Fixture(Duration.ofSeconds(2), Instant.MAX);
        var preparations = new AtomicInteger();
        var pending = fixture.pending(recordPreparations(preparations));
        var actions = fixture.actions(NOW);

        assertThat(pending.route()).isEqualTo("APPROVAL");
        assertThat(actions.approvalDeadline(pending))
                .isEqualTo(NOW.plusSeconds(2).truncatedTo(ChronoUnit.MILLIS));
        assertThat(actions.frame(pending).interactionCreatedCount()).isEqualTo(1);
        assertThat(preparations).hasValue(1);
        assertThat(fixture.calls).hasValue(0);
    }

    @ParameterizedTest
    @MethodSource("validProjectedDeadlines")
    void validProjectedDeadlineRemainsAvailableToUnboundedSession(Instant businessDeadline) {
        Fixture fixture = new Fixture(Duration.ofSeconds(2), businessDeadline);
        var preparations = new AtomicInteger();
        var pending = fixture.pendingSession(recordPreparations(preparations));
        var actions = fixture.actions(NOW);

        assertThat(pending.route()).isEqualTo("APPROVAL");
        assertThat(actions.frame(pending).deadline()).isNull();
        assertThat(actions.approvalDeadline(pending))
                .isEqualTo(businessDeadline.truncatedTo(ChronoUnit.MILLIS));
        assertThat(actions.frame(pending).interactionCreatedCount()).isEqualTo(1);
        assertThat(preparations).hasValue(1);
        assertThat(fixture.calls).hasValue(0);
    }

    private static Stream<Instant> validProjectedDeadlines() {
        return Stream.of(DurableScheduleTime.MINIMUM, DurableScheduleTime.MAXIMUM,
                DurableScheduleTime.MAXIMUM.plusNanos(999_999));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void gateFailureIsStillUnknownEvenWhenItUsesTheSchedulingException(boolean asynchronous) {
        var failure = org.junit.jupiter.api.Assertions.assertThrows(
                DurableScheduleTime.InvalidValueException.class,
                () -> DurableScheduleTime.requireWaitDeadlineAt(Instant.MAX, "gate-owned value"));
        Fixture fixture = new Fixture(Duration.ofSeconds(2), null, context -> {
            if (asynchronous) {
                return CompletableFuture.failedFuture(failure);
            }
            throw failure;
        });
        var preparations = new AtomicInteger();
        var managed = recordPreparations(preparations);

        assertThatThrownBy(() -> fixture.pendingSession(managed)).isSameAs(failure);
        var actions = fixture.actions(NOW, managed);
        assertThat(actions.frame(fixture.admissionInput).interactionCreatedCount()).isZero();
        assertThat(fixture.store.receipt(fixture.admissionInput.runId(), "admission", "admission",
                fixture.admissionInput.frameRef())).isEmpty();
        assertThat(fixture.store.receipt(fixture.admissionInput.runId(), "admission", "admission:result",
                fixture.admissionInput.frameRef())).isEmpty();
        assertThat(actions.reconcileAdmission(fixture.admissionInput, "admission"))
                .isInstanceOf(EffectReconcileOutcome.StillUnknown.class);
        assertThat(preparations).hasValue(0);
        assertThat(fixture.calls).hasValue(0);
        assertThat(fixture.admissionCalls).hasValue(1);
    }

    private static DurableAgentManagedRuntime recordPreparations(AtomicInteger preparations) {
        return new DurableAgentManagedRuntime() {
            @Override
            public Optional<String> prepare(DurableAgentFrame pending, DurableToolBinding binding,
                    ToolCall sourceCall, DurableEffectContext preparation) {
                preparations.incrementAndGet();
                return Optional.empty();
            }
        };
    }

    @Test
    void completedApprovalReplaysFirstApplicationObservationWithoutExtendingToolPermission() {
        Fixture fixture = new Fixture(Duration.ofSeconds(2), NOW.plusSeconds(1));
        var pending = fixture.pending();
        Instant accepted = NOW.plusMillis(100);
        var metadata = WaitOutcome.COMPLETED;
        var expected = NativeWaitTestSupport.approval(fixture
            .actions(NOW.plusSeconds(10)), pending, "APPROVED", "operator", "reviewed", metadata, "approval");
        assertThat(expected.route()).isEqualTo("TOOL");
        var documents = new EvidenceDocuments(fixture.store);
        var raw = documents.read(fixture.store
                    .receipt(pending.runId(), effectId("approval"), "approval", pending.frameRef())
                    .orElseThrow(), DurableAgentProcessActions.ApprovalObservation.class);
        assertThat(raw.waitObservation().outcome()).isEqualTo(metadata);
        assertThat(raw.waitObservation().requestId()).isEqualTo(pending.interaction().get("requestRef"));
        assertThat(raw.waitObservation().observedAt()).isEqualTo(NOW.plusSeconds(10));
        fixture.store.receipts.remove(pending.runId() + "/" + effectId("approval") + "/approval:result");
        assertThat(NativeWaitTestSupport.approval(fixture
            .actions(NOW.plusSeconds(20)), pending, "REJECTED", "other", "must not replace history", null, "approval"))
            .isEqualTo(expected);
        assertThatThrownBy(() -> fixture.actions(NOW.plusSeconds(20)).tool(expected, "tool"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("deadline expired");
        assertThat(fixture.calls).hasValue(0);
    }

    @Test
    void selectedStopRetainsOriginalApprovalAndReplayNeverSelectsAgain() {
        Fixture fixture = new Fixture(Duration.ofMinutes(5), NOW.plusSeconds(30));
        var pending = fixture.pending();
        var selections = new AtomicInteger();
        var managed = new DurableAgentManagedRuntime() {
            @Override public boolean resultSelectionEnabled(DurableAgentFrame originalInput) { return true; }
            @Override public Optional<String> selectResult(ResultSelection selection) {
                assertThat(selections.incrementAndGet()).isEqualTo(1);
                assertThat(selection.operation()).isEqualTo("approval");
                assertThat(selection.observationRef()).isEqualTo(fixture.store
                    .receipt(pending.runId(), effectId("selected-approval"), "approval", pending.frameRef()).orElseThrow());
                String stopped = selection.stopRefs().get("release.execution-revoked");
                fixture.store.confirm(pending.runId(), effectId("selected-approval"), "approval:result", pending.frameRef(), stopped);
                return Optional.of(stopped);
            }
        };
        var actions = fixture.actions(NOW.plusSeconds(2), managed);
        var metadata = WaitOutcome.COMPLETED;
        var stopped = NativeWaitTestSupport.approval(actions, pending, "APPROVED", "original-operator", "original-review", metadata, "selected-approval");
        assertThat(stopped.route()).isEqualTo("DONE");
        assertThat(actions.frame(stopped).outcome().termination()).isEqualTo(RunTermination.REJECTED);
        assertThat(actions.frame(stopped).outcome().reasonCode()).isEqualTo("release.execution-revoked");
        String original = fixture.store.receipt(pending.runId(), effectId("selected-approval"), "approval", pending.frameRef()).orElseThrow();
        byte[] originalBytes = fixture.store.get(original);
        var observed = new EvidenceDocuments(fixture.store).read(original, DurableAgentProcessActions.ApprovalObservation.class);
        assertThat(observed.decision().outcome().name()).isEqualTo("APPROVED");
        assertThat(observed.decision().actor()).isEqualTo("original-operator");
        assertThat(observed.decision().reason()).isEqualTo("original-review");
        assertThat(observed.waitObservation().outcome()).isEqualTo(metadata);
        assertThat(observed.waitObservation().observedAt()).isEqualTo(NOW.plusSeconds(2));
        assertThat(NativeWaitTestSupport.approval(fixture.actions(NOW.plusSeconds(100), managed), pending, "REJECTED", "replacement-operator", "replacement-review", null, "selected-approval")).isEqualTo(stopped);
        assertThat(fixture.store.get(original)).isEqualTo(originalBytes);
        assertThat(selections).hasValue(1);
        assertThat(fixture.model.requests()).hasSize(1);
        assertThat(fixture.calls).hasValue(0);
    }

    @Test
    void expiredMetadataIgnoresStaleApprovedPayloadAndClassifiesTheEffectiveBoundary() {
        Fixture businessFirst = new Fixture(Duration.ofSeconds(3), NOW.plusSeconds(1));
        var pending = businessFirst.pending();
        Instant effective = Instant.parse(pending.interaction().get("deadline"));
        var rejected = NativeWaitTestSupport.approval(businessFirst
            .actions(NOW.plusSeconds(20)), pending, "APPROVED", "stale", "stale", WaitOutcome.TIMED_OUT,
                    "approval");
        assertThat(businessFirst.actions(NOW).frame(rejected).outcome().reasonCode()).isEqualTo("approval.expired");
        Fixture runFirst = new Fixture(Duration.ofSeconds(1), NOW.plusSeconds(3));
        var runPending = runFirst.pending();
        Instant runCutoff = Instant.parse(runPending.interaction().get("deadline"));
        assertThat(runCutoff).isBefore(NOW.plusSeconds(1));
        var expired = NativeWaitTestSupport.approval(runFirst
            .actions(NOW.plusSeconds(20)), runPending, "APPROVED", "stale", "stale",
                    WaitOutcome.TIMED_OUT, "approval");
        assertThat(runFirst.actions(NOW).frame(expired).outcome().termination()).isEqualTo(RunTermination.LIMIT_REACHED);
        assertThat(runFirst.calls).hasValue(0);
    }

    @Test
    void missingNativeOutcomeCannotCreateAnApprovalReceipt() {
        Fixture fixture = new Fixture(Duration.ofSeconds(3), NOW.plusSeconds(1));
        var pending = fixture.pending();
        assertThatThrownBy(() -> NativeWaitTestSupport.approval(fixture.actions(NOW), pending,
                "APPROVED", "operator", "reviewed", null, "missing"))
                .hasMessageContaining("Committed Wait outcome is unavailable");
        assertThat(fixture.store.receipts.keySet()).noneMatch(key -> key.endsWith("/approval"));
        assertThat(fixture.calls).hasValue(0);
    }

    @Test
    void contradictoryRetainedDecisionCannotBeReplayedAsAnApproval() {
        for (var decision : List.of(
                DurableToolApprovalDecision.approve("original-operator", "original-review"),
                DurableToolApprovalDecision.reject("original-operator", "original-review"))) {
            Fixture fixture = new Fixture(Duration.ofSeconds(3), NOW.plusSeconds(1));
            var pending = fixture.pending();
            var original = new DurableAgentProcessActions.ApprovalObservation(decision,
                    new DurableWaitObservation(pending.interaction().get("requestRef"), WaitOutcome.TIMED_OUT, NOW));
            String ref = new EvidenceDocuments(fixture.store).save(original);
            fixture.store.confirm(pending.runId(), effectId("contradictory"), "approval", pending.frameRef(), ref);
            byte[] originalBytes = fixture.store.get(ref);
            assertThatThrownBy(() -> NativeWaitTestSupport.approval(fixture.actions(NOW.plusSeconds(10)), pending,
                    "EXPIRED", "replacement-operator", "replacement-review", null, "contradictory"))
                    .hasMessageContaining("contradicts");
            assertThat(fixture.store.receipts.keySet()).noneMatch(key -> key.endsWith("/approval:result"));
            assertThat(fixture.store.get(ref)).isEqualTo(originalBytes);
            assertThat(fixture.calls).hasValue(0);
        }
    }

    @Test
    void completedHostExpiryRetainsBusinessDecisionWithoutBecomingARunTimeout() {
        Fixture fixture = new Fixture(Duration.ofSeconds(2), NOW.plusSeconds(10));
        var pending = fixture.pending();
        assertThat(pending.interaction().get("deadline"))
                .isEqualTo(NOW.plusSeconds(2).truncatedTo(ChronoUnit.MILLIS).toString());
        var actions = fixture.actions(NOW.plusSeconds(20));
        var rejected = NativeWaitTestSupport.approval(actions, pending, "EXPIRED", "host-policy",
                "business opportunity withdrawn", WaitOutcome.COMPLETED, "host-expiry");
        assertThat(actions.frame(rejected).outcome().termination()).isEqualTo(RunTermination.REJECTED);
        assertThat(actions.frame(rejected).outcome().reasonCode()).isEqualTo("approval.expired");
        String ref = fixture.store.receipt(pending.runId(), effectId("host-expiry"), "approval",
                pending.frameRef()).orElseThrow();
        byte[] originalBytes = fixture.store.get(ref);
        var original = new EvidenceDocuments(fixture.store).read(ref, DurableAgentProcessActions.ApprovalObservation.class);
        assertThat(original.decision()).isEqualTo(
                DurableToolApprovalDecision.expire("host-policy", "business opportunity withdrawn"));
        assertThat(original.waitObservation().outcome()).isEqualTo(WaitOutcome.COMPLETED);
        assertThat(original.waitObservation().observedAt()).isEqualTo(NOW.plusSeconds(20));
        assertThat(NativeWaitTestSupport.approval(fixture.actions(NOW.plusSeconds(100)), pending,
                "APPROVED", "replacement-operator", "replacement-review", null, "host-expiry")).isEqualTo(rejected);
        assertThat(fixture.store.get(ref)).isEqualTo(originalBytes);
        assertThat(fixture.calls).hasValue(0);
        assertThat(fixture.model.requests()).hasSize(1);
    }
    @Test
    void aCorruptRawReceiptIsNotTreatedAsMissingEvidence() {
        Fixture fixture = new Fixture(Duration.ofSeconds(3), NOW.plusSeconds(1));
        var pending = fixture.pending();
        NativeWaitTestSupport.approval(fixture
            .actions(NOW), pending, "APPROVED", "operator", "reviewed",
                    WaitOutcome.COMPLETED, "approval");
        fixture.store.receipts.remove(pending.runId() + "/" + effectId("approval") + "/approval:result");
        String raw = fixture.store.receipt(pending.runId(), effectId("approval"), "approval", pending.frameRef()).orElseThrow();
        fixture.store.content.remove(raw);
        assertThatThrownBy(() -> NativeWaitTestSupport.approval(fixture
            .actions(NOW), pending, "APPROVED", "operator", "reviewed",
                    WaitOutcome.COMPLETED, "approval"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Missing evidence");
        assertThat(fixture.calls).hasValue(0);
    }


    @Test
    void outcomeStillRequiresOriginalRunEffectAndFrozenRequestDeadline() {
        Fixture fixture = new Fixture(Duration.ofSeconds(3), NOW.plusSeconds(1));
        var pending = fixture.pending();
        var actions = fixture.actions(NOW.plusSeconds(50));
        String id = effectId("exact-native-approval");
        assertThatThrownBy(() -> actions.approval(pending, "APPROVED", "operator", "reviewed",
                WaitOutcome.COMPLETED, id)).hasMessageContaining("native Effect invocation is unavailable");
        assertThatThrownBy(() -> io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(
                pending.runId(), id, () -> actions.approval(pending, "APPROVED", "operator", "reviewed",
                        WaitOutcome.COMPLETED, effectId("another-effect"))))
                .hasMessageContaining("another Run or Effect");
        assertThatThrownBy(() -> io.github.ohyusu.longo.durable.context.ContextNativeTestScope.run(
                UUID.randomUUID().toString(), id, () -> actions.approval(pending, "APPROVED", "operator", "reviewed",
                        WaitOutcome.COMPLETED, id))).hasMessageContaining("another Run or Effect");
        var changed = new java.util.LinkedHashMap<>(pending.interaction());
        changed.put("deadline", Instant.parse(changed.get("deadline")).plusSeconds(1).toString());
        var wrong = new DurableAgentContinuation(pending.runId(),pending.frameRef(),pending.route(),pending.recoveryPlan(),changed);
        assertThatThrownBy(() -> NativeWaitTestSupport.approval(actions,wrong,"APPROVED","operator","reviewed",
                WaitOutcome.COMPLETED,"wrong-deadline")).hasMessageContaining("deadline changed");
        assertThat(fixture.store.receipts.keySet()).noneMatch(key -> key.endsWith("/approval"));
        assertThat(fixture.calls).hasValue(0);
    }

    private static final class Fixture {
        private final TestEvidenceStore store = new TestEvidenceStore();
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger admissionCalls = new AtomicInteger();
        private final DurableAgentDeployment deployment;
        private final ScriptedModel model;
        private final Duration runDuration;
        private DurableAgentContinuation admissionInput;

        private Fixture(Duration runDuration, Instant businessDeadline) {
            this(runDuration, businessDeadline, null);
        }

        private Fixture(Duration runDuration, Instant businessDeadline, DurableToolAdmissionGate admissionGate) {
            this.runDuration = runDuration;
            Tool tool = Tool
                .builder("write")
                .description("Write one exact value")
                .effect(EffectKind.WRITE)
                .synchronous((input, context) -> ToolResult.success("unused"))
                .build();
            model = new ScriptedModel("model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("tool"), "",
                        List.of(new ToolCall(ToolCallId.of("call"), "write", "{}")))));
            var agent =
                    Agent
                .builder()
                .id("approval-test")
                .version("1")
                .instructions("Use tool")
                .model(model)
                .tool(tool)
                .build();
            var binding = DurableToolBinding.manual(new ResolvedTool(ContributionIdentity.of("harness.agent:"
                            + agent.id().value(), agent.version()), tool), "b".repeat(64), (input, context) -> {
                calls.incrementAndGet();
                return ToolResult.success("written");
            });
            DurableToolAdmissionGate gate = admissionGate != null ? admissionGate
                    : context -> CompletableFuture.completedFuture(businessDeadline == null
                            ? DurableToolAdmissionDecision.requireApproval("review", "Review exact call", "test")
                            : DurableToolAdmissionDecision.requireApproval("review", "Review exact call", "test",
                                    businessDeadline));
            deployment = new DurableAgentDeployment(agent,
                    AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "0".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))
                            .withResponseWindow(Duration.ofSeconds(30))), List.of(binding),
                    new DurableAgentHostPolicy(Optional.of(context -> {
                        admissionCalls.incrementAndGet();
                        return gate.admit(context);
                    }), Optional.empty(), "c".repeat(64)));
        }

        private DurableAgentProcessActions actions(Instant at) {
            return actions(at, DurableAgentManagedRuntime.PREVIEW);
        }

        private DurableAgentProcessActions actions(Instant at, DurableAgentManagedRuntime managed) {
            return new DurableAgentProcessActions(digest -> Optional.of(deployment), store,
                    Clock.fixed(at, ZoneOffset.UTC), managed);
        }

        private DurableAgentContinuation pending() {
            return pending(DurableAgentManagedRuntime.PREVIEW);
        }

        private DurableAgentContinuation pending(DurableAgentManagedRuntime managed) {
            return pending(DurableAgentProcess.initialFrame(deployment, request(),
                    RunId.of(UUID.randomUUID().toString()), NOW), managed);
        }

        private DurableAgentContinuation pendingSession(DurableAgentManagedRuntime managed) {
            var history = new DurableAgentInvocationHistory(SessionId.of("approval-session"), 0, List.of());
            return pending(DurableAgentProcess.initialSessionFrame(deployment, request(),
                    RunId.of(UUID.randomUUID().toString()), NOW, null, history), managed);
        }

        private AgentRequest request() {
            return new AgentRequest(List.of(AgentMessage.user(MessageId.of("user"), "go")), Map.of(),
                    RunLimits.builder().maxDuration(runDuration).build());
        }

        private DurableAgentContinuation pending(DurableAgentFrame initialFrame, DurableAgentManagedRuntime managed) {
            var actions = actions(NOW, managed);
            var initial = actions.initial(initialFrame);
            admissionInput = actions.provider(actions.materialize(initial, "materialize"), "provider");
            return actions.admission(admissionInput, "admission");
        }
    }
}
