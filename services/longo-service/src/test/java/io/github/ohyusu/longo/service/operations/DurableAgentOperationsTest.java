package io.github.ohyusu.longo.service.operations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolInspection;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolResultResolution;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import io.github.ohyusu.longo.http.ManagementPrincipal.Permission;
import io.github.ohyusu.longo.service.DomainKey;
import io.github.ohyusu.longo.service.operations.DurableAgentOperations.*;
import com.alibaba.compileflow.durable.api.DurableOperatorService;
import com.alibaba.compileflow.durable.api.command.PauseRunCommand;
import com.alibaba.compileflow.durable.api.command.ResolveEffectCommand;
import com.alibaba.compileflow.durable.api.command.ResolveOutboxEventCommand;
import com.alibaba.compileflow.durable.api.command.ResumeRunCommand;
import com.alibaba.compileflow.durable.api.outbox.OutboxEvent;
import com.alibaba.compileflow.durable.api.outbox.OutboxEventPage;
import com.alibaba.compileflow.durable.api.outbox.OutboxEventQuery;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunControl;
import com.alibaba.compileflow.durable.api.run.ProcessRunControlState;
import com.alibaba.compileflow.durable.api.run.ProcessRunDefinition;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunPage;
import com.alibaba.compileflow.durable.api.run.ProcessRunQuery;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ProcessRunTermination;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.api.timeline.ProcessTimelinePage;
import com.alibaba.compileflow.durable.api.timeline.ProcessTimelineQuery;
import com.alibaba.compileflow.durable.api.work.ActiveWorkPage;
import com.alibaba.compileflow.durable.api.work.ActiveWorkQuery;
import com.alibaba.compileflow.durable.api.run.ActiveWorkSummary;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Finite authorization and routing boundary tests. The borrowed native functions record calls;
 * they do not emulate a CF ledger or claim PostgreSQL idempotence/recovery qualification.
 * The independent campaign consumer supplies the actual native/SQL recovery oracle.
 */
class DurableAgentOperationsTest {
    private static final DomainKey DOMAIN = DomainKey.of("tenant-a", "campaigns");
    private static final RunId RUN = new RunId("527995b0-870a-4f3b-905c-954c3ec5cf6d");
    private static final String EFFECT = "047995b0-870a-4f3b-905c-954c3ec5cf6d";
    private static final String V1 = "a".repeat(64), V2 = "b".repeat(64);
    private static final ManagementPrincipal PRINCIPAL = new ManagementPrincipal("tenant-a", "campaigns",
            new IntentActor("enterprise-idp", "operator-7", ActorKind.HUMAN), EnumSet.allOf(Permission.class));
    private static final ReconcileCommand COMMAND = new ReconcileCommand(RUN, EFFECT, 9L, "verify original publication",
            "incident-27");
    private static final Instant NOW = Instant.parse("2026-11-18T00:00:00Z");

    @Test
    void foreignDomainIsRejectedBeforeReadingAnything() {
        Fixture fixture = new Fixture();
        ManagementPrincipal foreign = new ManagementPrincipal("tenant-b", "campaigns", PRINCIPAL.actor(),
                PRINCIPAL.permissions());
        assertThatThrownBy(() -> fixture.gate().getRun(foreign, RUN, ignored -> true))
                .isInstanceOf(SecurityException.class);
        assertThat(fixture.operator.reads).isZero();
        assertThat(fixture.inspections.get()).isZero();
    }

    @Test
    void exactRunOwnershipProtectsBothNativePageQueriesBeforeLookup() {
        Fixture fixture = new Fixture();
        RunId another = new RunId("637995b0-870a-4f3b-905c-954c3ec5cf6d");
        ProcessRunId nativeId = new ProcessRunId(another.value());
        assertThatThrownBy(() -> fixture.gate().listActiveWork(PRINCIPAL,
                ActiveWorkQuery.firstPage(nativeId, 20), ignored -> true)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> fixture.gate().listTimeline(PRINCIPAL,
                ProcessTimelineQuery.firstPage(nativeId, 20), ignored -> true)).isInstanceOf(SecurityException.class);
        assertThat(fixture.operator.reads).isZero();
    }

    @Test
    void statusPermissionDoesNotRevealRecoveryPayload() {
        Fixture fixture = new Fixture();
        ManagementPrincipal readOnly = new ManagementPrincipal("tenant-a", "campaigns", PRINCIPAL.actor(),
                EnumSet.of(Permission.READ_OPERATIONS));
        assertThat(fixture.gate().getRun(readOnly, RUN, ignored -> true)).isPresent();
        assertThatThrownBy(() -> fixture.gate().inspectTool(readOnly, RUN, EFFECT, ignored -> true))
                .isInstanceOf(SecurityException.class);
        assertThat(fixture.inspections.get()).isZero();
    }

    @Test
    void reconciliationPermissionDoesNotBypassIndependentPayloadPermission() {
        Fixture fixture = new Fixture();
        ManagementPrincipal reconcileOnly = new ManagementPrincipal("tenant-a", "campaigns", PRINCIPAL.actor(),
                EnumSet.of(Permission.READ_OPERATIONS, Permission.RECONCILE_TOOL_RESULT));
        assertThatThrownBy(() -> fixture.gate().reconcile(reconcileOnly, COMMAND, ignored -> true))
                .isInstanceOf(SecurityException.class);
        assertThat(fixture.inspections.get()).isZero();
        assertThat(fixture.queries.get()).isZero();
    }

    @Test
    void currentAuthorityExceptionsFailClosedWithoutSourceReads() {
        Fixture fixture = new Fixture();
        assertThatThrownBy(() -> fixture.gate().getRun(PRINCIPAL, RUN, ignored -> {
            throw new IllegalStateException("private authorization failure");
        })).isInstanceOf(SecurityException.class).hasMessage("Current management authority is unavailable");
        assertThat(fixture.operator.reads).isZero();
    }

    @Test
    void statusReadRechecksAuthorityBeforeDisclosure() {
        Fixture fixture = new Fixture();
        fixture.operator.afterRead = () -> fixture.current.set(false);
        assertThatThrownBy(() -> fixture.gate().getRun(PRINCIPAL, RUN, ignored -> fixture.current.get()))
                .isInstanceOf(SecurityException.class);
        assertThat(fixture.operator.reads).isEqualTo(1);
    }

    @Test
    void payloadReadRechecksAuthorityAndResourceBeforeDisclosure() {
        Fixture fixture = new Fixture();
        fixture.afterInspection = () -> fixture.resourceAllowed.set(false);
        assertThatThrownBy(() -> fixture.gate().inspectTool(PRINCIPAL, RUN, EFFECT, ignored -> true))
                .isInstanceOf(SecurityException.class);
        assertThat(fixture.inspections.get()).isEqualTo(1);
        assertThat(fixture.queries.get()).isZero();
    }

    @Test
    void sameNamedV2ToolCannotReplaceOriginalV1ProofBinding() {
        Fixture fixture = new Fixture();
        fixture.resolver = (domain, original) -> new BoundProofQuery(V2, fixture.operation(), fixture.query());
        assertThatThrownBy(() -> fixture.reconcile()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("binding");
        assertThat(fixture.queries.get()).isZero();
        assertThat(fixture.submissions).isEmpty();
    }

    @Test
    void originalV1BindingRemainsSelectedWhenV2SameNamedToolExists() {
        Fixture fixture = new Fixture();
        AtomicInteger v1 = new AtomicInteger(), v2 = new AtomicInteger();
        Map<String, Supplier<BusinessProof>> versions = Map.of(V1, () -> {
            v1.incrementAndGet();
            return BusinessProof.result(fixture.operation(), fixture.result);
        }, V2, () -> {
            v2.incrementAndGet();
            return BusinessProof.unresolved(fixture.operation(), BusinessProof.Kind.UNVERIFIABLE);
        });
        fixture.resolver = (domain, original) -> new BoundProofQuery(original.bindingDigest(), fixture.operation(),
                versions.get(original.bindingDigest()));
        assertThat(fixture.reconcile().resultSubmitted()).isTrue();
        assertThat(v1.get()).isEqualTo(1);
        assertThat(v2.get()).isZero();
    }

    @Test
    void changedFinalInputCannotBeReboundByAProofAdapter() {
        Fixture fixture = new Fixture();
        ToolInvocation altered = new ToolInvocation(RUN, fixture.original.invocation().turnId(),
                fixture.original.invocation().callId(), "publish", ToolInput.json("{\"campaign\":\"another\"}"), Map.of());
        BusinessOperation changed = BusinessOperation.of("business-a", "campaign-17", "original-key", altered);
        fixture.resolver = (domain, original) -> new BoundProofQuery(V1, changed, fixture.query());
        assertThatThrownBy(fixture::reconcile).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("final invocation");
        assertThat(fixture.queries.get()).isZero();
        assertThat(fixture.submissions).isEmpty();
    }

    @Test
    void proofForAnotherOperationIsRejectedWithoutNativeSubmission() {
        Fixture fixture = new Fixture();
        fixture.proof = () -> BusinessProof.result(BusinessOperation.of("business-a", "campaign-18", "wrong-key",
                fixture.original.invocation()), fixture.result);
        assertThatThrownBy(fixture::reconcile).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("another original operation");
        assertThat(fixture.submissions).isEmpty();
    }

    @Test
    void allUnresolvedProofKindsStayUnsubmittedIncludingWholeOperationNonExecution() {
        for (BusinessProof.Kind kind : BusinessProof.Kind.values()) {
            if (kind == BusinessProof.Kind.OPERATION_RESULT) continue;
            Fixture fixture = new Fixture();
            fixture.proof = () -> BusinessProof.unresolved(fixture.operation(), kind);
            Reconciliation result = fixture.reconcile();
            assertThat(result.resultSubmitted()).as(kind.name()).isFalse();
            assertThat(result.proofKind()).isEqualTo(kind);
            assertThat(result.toolOutcome()).isEmpty();
            assertThat(fixture.submissions).isEmpty();
        }
    }

    @Test
    void missingReceiptIsUnverifiableNotProofOfNonExecution() {
        Fixture fixture = new Fixture();
        fixture.proof = () -> null;
        Reconciliation result = fixture.reconcile();
        assertThat(result.proofKind()).isEqualTo(BusinessProof.Kind.UNVERIFIABLE);
        assertThat(result.resultSubmitted()).isFalse();
        assertThat(fixture.submissions).isEmpty();
    }

    @Test
    void currentPermissionRevokedDuringProofIoPreventsSubmission() {
        Fixture fixture = new Fixture();
        fixture.proof = () -> {
            fixture.current.set(false);
            return BusinessProof.result(fixture.operation(), fixture.result);
        };
        assertThatThrownBy(fixture::reconcile).isInstanceOf(SecurityException.class);
        assertThat(fixture.submissions).isEmpty();
    }

    @Test
    void resourceRevokedDuringProofIoPreventsSubmission() {
        Fixture fixture = new Fixture();
        fixture.proof = () -> {
            fixture.resourceAllowed.set(false);
            return BusinessProof.result(fixture.operation(), fixture.result);
        };
        assertThatThrownBy(fixture::reconcile).isInstanceOf(SecurityException.class);
        assertThat(fixture.submissions).isEmpty();
    }

    @Test
    void nativeMutationGuardRechecksAfterItsOwnReads() {
        Fixture fixture = new Fixture();
        fixture.nativeConfirmation = (resolution, guard) -> {
            fixture.current.set(false);
            guard.run();
            fixture.submissions.add(resolution);
            return fixture.operator.run;
        };
        assertThatThrownBy(fixture::reconcile).isInstanceOf(SecurityException.class);
        assertThat(fixture.submissions).isEmpty();
    }

    @Test
    void repeatAfterLostResponseReachesSameNativeCommandWithoutActiveWorkPrecheck() {
        Fixture fixture = new Fixture();
        fixture.nativeConfirmation = (resolution, guard) -> {
            guard.run();
            fixture.submissions.add(resolution);
            if (fixture.submissions.size() == 1) throw new IllegalStateException("response unavailable after submission");
            return fixture.operator.run;
        };
        assertThatThrownBy(fixture::reconcile).isInstanceOf(IllegalStateException.class);
        Reconciliation repeat = fixture.reconcile();
        assertThat(repeat.resultSubmitted()).isTrue();
        assertThat(fixture.submissions).hasSize(2);
        assertThat(fixture.submissions.get(1)).isEqualTo(fixture.submissions.get(0));
        assertThat(fixture.submissions.get(1).expectedReviewRevision()).isEqualTo(9);
        assertThat(fixture.operator.activeWorkReads).isZero();
    }

    @Test
    void nativeCancelledRunAndKnownToolFailureRemainSeparateFacts() {
        Fixture fixture = new Fixture();
        fixture.operator.run = run(ProcessRunStatus.CANCELLED);
        fixture.result = new ToolResult(ToolResult.Outcome.KNOWN_FAILURE, ToolResult.Disposition.STOP,
                "domain rejected original operation", "STALE_REVISION", Map.of());
        Reconciliation result = fixture.reconcile();
        assertThat(result.run()).isSameAs(fixture.operator.run);
        assertThat(result.run().status()).isEqualTo(ProcessRunStatus.CANCELLED);
        assertThat(result.toolOutcome()).contains(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(result.resultSubmitted()).isTrue();
    }

    @Test
    void succeededToolReceiptIsNotPromotedToADomainBusinessSuccess() {
        Fixture fixture = new Fixture();
        fixture.result = new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE,
                "{\"outcome\":\"REJECTED\",\"reason\":\"STALE_REVISION\"}", "", Map.of());
        Reconciliation result = fixture.reconcile();
        assertThat(result.toolOutcome()).contains(ToolResult.Outcome.SUCCEEDED);
        assertThat(fixture.submissions.get(0).result()).isEqualTo(fixture.result);
        assertThat(fixture.audits.toString()).doesNotContain("STALE_REVISION", "campaign-17", "original-key");
    }

    @Test
    void failedAuditBeforeSubmissionCannotAdvanceNativeFacts() {
        Fixture fixture = new Fixture();
        fixture.audit = event -> { throw new IllegalStateException("audit unavailable"); };
        assertThatThrownBy(fixture::reconcile).isInstanceOf(IllegalStateException.class);
        assertThat(fixture.submissions).isEmpty();
    }

    @Test
    void failedAuditAfterSubmissionDoesNotEraseTheOriginalCommand() {
        Fixture fixture = new Fixture();
        fixture.audit = event -> {
            if (event.stage() == AuditStage.RESULT_SUBMITTED) throw new IllegalStateException("audit ACK unavailable");
        };
        assertThatThrownBy(fixture::reconcile).isInstanceOf(IllegalStateException.class);
        assertThat(fixture.submissions).hasSize(1);
        assertThat(fixture.submissions.get(0).effectId()).isEqualTo(EFFECT);
    }

    private static ProcessRun run(ProcessRunStatus status) {
        ProcessRunTermination termination = status == ProcessRunStatus.CANCELLED
                ? new ProcessRunTermination(ProcessRunTermination.Kind.CANCELLED, NOW, null, null,
                UUID.fromString(RUN.value()), "USER", ProcessStopPolicy.waitConfirmed(), null, List.of()) : null;
        return new ProcessRun(new ProcessRunId(RUN.value()), "default", "agent", null, status,
                new ProcessRunControl(ProcessRunControlState.ACTIVE, 0), ActiveWorkSummary.NONE, NOW, null, null, null,
                termination, NOW, NOW, status.isTerminal() ? NOW : null);
    }

    private static final class Fixture {
        final RecordingOperator operator = new RecordingOperator();
        final AtomicBoolean current = new AtomicBoolean(true), resourceAllowed = new AtomicBoolean(true);
        final AtomicInteger inspections = new AtomicInteger(), queries = new AtomicInteger();
        final ToolInspection original = new ToolInspection(V1, new ToolInvocation(RUN, new TurnId("turn-1"),
                new ToolCallId("call-1"), "publish", ToolInput.json("{\"campaign\":\"campaign-17\"}"), Map.of()));
        final List<ToolResultResolution> submissions = new ArrayList<>();
        final List<AuditEvent> audits = new ArrayList<>();
        Runnable afterInspection = () -> {};
        ToolResult result = new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE,
                "original-receipt", "", Map.of());
        Supplier<BusinessProof> proof = () -> BusinessProof.result(operation(), result);
        ProofResolver resolver = (domain, value) -> new BoundProofQuery(V1, operation(), query());
        AuditSink audit = audits::add;
        BiFunction<ToolResultResolution, Runnable, ProcessRun> nativeConfirmation = (resolution, guard) -> {
            guard.run();
            submissions.add(resolution);
            return operator.run;
        };

        BusinessOperation operation() {
            return BusinessOperation.of("business-a", "campaign-17", "original-key", original.invocation());
        }

        Supplier<BusinessProof> query() {
            return () -> {
                queries.incrementAndGet();
                return proof.get();
            };
        }

        DurableAgentOperations gate() {
            AccessPolicy access = new AccessPolicy() {
                public boolean mayAccessRun(ManagementPrincipal principal, DomainKey domain, RunId runId,
                        Permission permission) {
                    return DOMAIN.equals(domain) && RUN.equals(runId);
                }

                public boolean mayAccessTool(ManagementPrincipal principal, DomainKey domain, ToolInspection value,
                        Permission permission) {
                    return resourceAllowed.get() && original.equals(value);
                }
            };
            return new DurableAgentOperations(DOMAIN, operator, (run, effect) -> {
                inspections.incrementAndGet();
                assertThat(run).isEqualTo(RUN);
                assertThat(effect).isEqualTo(EFFECT);
                afterInspection.run();
                return original;
            }, nativeConfirmation, access, resolver, audit);
        }

        Reconciliation reconcile() {
            return gate().reconcile(PRINCIPAL, COMMAND, ignored -> current.get());
        }
    }

    private static final class RecordingOperator implements DurableOperatorService {
        ProcessRun run = run(ProcessRunStatus.SUCCEEDED);
        int reads, activeWorkReads;
        Runnable afterRead = () -> {};

        public Optional<ProcessRun> getRun(ProcessRunId runId) {
            reads++;
            assertThat(runId).isEqualTo(run.runId());
            afterRead.run();
            return Optional.of(run);
        }

        public ActiveWorkPage listActiveWork(ActiveWorkQuery query) {
            activeWorkReads++;
            throw new AssertionError("Reconciliation must not require unresolved-work membership");
        }

        public ProcessTimelinePage listTimeline(ProcessTimelineQuery query) { throw new AssertionError("not authorized"); }
        public Optional<ProcessRunDefinition> getRunDefinition(ProcessRunId runId) { throw new AssertionError("not used"); }
        public ProcessRunPage listRuns(ProcessRunQuery query) { throw new AssertionError("no global enumeration"); }
        public ProcessRun pauseRun(PauseRunCommand command) { throw new AssertionError("no alternate control"); }
        public ProcessRun resumeRun(ResumeRunCommand command) { throw new AssertionError("no alternate control"); }
        public Optional<OutboxEvent> getOutboxEvent(ProcessRunId runId, String eventId) { throw new AssertionError("not used"); }
        public OutboxEventPage listOutboxEvents(OutboxEventQuery query) { throw new AssertionError("not used"); }
        public ProcessRun resolveEffect(ResolveEffectCommand command) { throw new AssertionError("must use original Longo recovery"); }
        public OutboxEvent resolveOutboxEvent(ResolveOutboxEventCommand command) { throw new AssertionError("not used"); }
    }
}
