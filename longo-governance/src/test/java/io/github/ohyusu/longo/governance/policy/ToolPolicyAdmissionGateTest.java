package io.github.ohyusu.longo.governance.policy;

import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import java.util.concurrent.CompletionStage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.ToolAdmissionContext;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import io.github.ohyusu.longo.governance.policy.PolicyDecision;
import io.github.ohyusu.longo.governance.policy.ToolPolicyContext;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ToolPolicyAdmissionGateTest {
    private static final Instant NOW = Instant.parse("2026-08-14T12:00:00Z");
    private static final Instant DEADLINE = NOW.plusSeconds(30);

    @Test
    void allowExposesExactFactsAndNeverRequestsApproval() {
        AtomicReference<ToolPolicyContext> observed = new AtomicReference<>();
        AtomicInteger approvalRequests = new AtomicInteger();
        ToolPolicyAdmissionGate gate = gate(context -> {
            observed.set(context);
            return CompletableFuture.completedFuture(PolicyDecision.allow("policy.allow", "allowed"));
        }, request -> {
            approvalRequests.incrementAndGet();
            return CompletableFuture.failedFuture(new AssertionError("approval must not be requested"));
        }, Set.of("workspace.write", "network.read"));

        ToolAdmissionContext input = context();
        AdmissionDecision result = join(gate.admit(input));

        assertThat(result.outcome()).isEqualTo(AdmissionDecision.Outcome.ACCEPT);
        assertThat(approvalRequests).hasValue(0);
        assertThat(observed.get().call()).isEqualTo(input.call());
        assertThat(observed.get().tool()).isEqualTo(input.tool().spec());
        assertThat(observed.get().effectKind()).isEqualTo(EffectKind.WRITE);
        assertThat(observed.get().grantedCapabilities()).containsExactlyInAnyOrder("workspace.write", "network.read");
        assertThat(observed.get().requestMetadata()).containsExactlyInAnyOrderEntriesOf(input.requestMetadata());
    }

    @Test
    void denyPreservesPolicyReasonAndNeverRequestsApproval() {
        AtomicInteger approvalRequests = new AtomicInteger();
        ToolPolicyAdmissionGate gate = gate(context -> CompletableFuture.completedFuture(PolicyDecision.deny("workspa"
                        + "ce.denied", "outside allowed root")),
                request -> {
                    approvalRequests.incrementAndGet();
                    return CompletableFuture.completedFuture(approved(NOW));
                }, Set.of());

        AdmissionDecision result = join(gate.admit(context()));

        assertThat(result).isEqualTo(AdmissionDecision.reject("workspace.denied", "outside allowed root"));
        assertThat(approvalRequests).hasValue(0);
    }

    @Test
    void approvalBindsTheExactCallPolicyAndDeadline() {
        AtomicReference<ApprovalRequest> observed = new AtomicReference<>();
        ToolPolicyAdmissionGate gate = gate(context -> CompletableFuture.completedFuture(PolicyDecision.requireApproval("a"
                        + "pproval.required", "write needs a human", "workspace-write-v2")),
                request -> {
                    observed.set(request);
                    return CompletableFuture.completedFuture(approved(NOW.plusSeconds(1)));
                }, Set.of("workspace.write"));

        ToolAdmissionContext input = context();
        AdmissionDecision result = join(gate.admit(input));

        assertThat(result.outcome()).isEqualTo(AdmissionDecision.Outcome.ACCEPT);
        ApprovalRequest request = observed.get();
        assertThat(request.approvalId()).isEqualTo("approval_exact");
        assertThat(request.runId()).isEqualTo(input.runId());
        assertThat(request.turnId()).isEqualTo(input.turnId());
        assertThat(request.call()).isEqualTo(input.call());
        assertThat(request.tool()).isEqualTo(input.tool().spec());
        assertThat(request.effectKind()).isEqualTo(EffectKind.WRITE);
        assertThat(request.timeout()).isEqualTo(Duration.ofSeconds(7));
        assertThat(request.policy()).isEqualTo("workspace-write-v2");
        assertThat(request.expiresAt()).isEqualTo(DEADLINE);
    }

    @Test
    void rejectionAndDeadlineEqualityFailClosed() {
        ToolPolicyAdmissionGate rejected = gate(context -> CompletableFuture.completedFuture(PolicyDecision.requireApproval("a"
                        + "pproval.required", "review", "write")),
                request -> CompletableFuture.completedFuture(
                        new ApprovalDecision(ApprovalDecision.Outcome.REJECTED, "reviewer", "unsafe", NOW.plusSeconds(1))),
                Set.of());
        ToolPolicyAdmissionGate atDeadline = gate(context -> CompletableFuture.completedFuture(PolicyDecision.requireApproval("a"
                        + "pproval.required", "review", "write")),
                request -> CompletableFuture.completedFuture(approved(DEADLINE)), Set.of());

        assertThat(join(rejected.admit(context()))).isEqualTo(AdmissionDecision.reject("approval.rejected", "unsafe"));
        assertThat(join(atDeadline.admit(context())).reasonCode()).isEqualTo("approval.expired");
    }

    @Test
    void nullPolicyOrApprovalResultsFailTheGate() {
        ToolPolicyAdmissionGate nullPolicyStage =
                gate(context -> null, request -> CompletableFuture.completedFuture(approved(NOW)), Set.of());
        ToolPolicyAdmissionGate nullApprovalDecision = gate(context -> CompletableFuture.completedFuture(PolicyDecision.requireApproval("a"
                        + "pproval.required", "review", "write")), request -> CompletableFuture.completedFuture(null),
                Set.of());

        assertThatThrownBy(() -> join(nullPolicyStage.admit(context())))
            .isInstanceOf(CompletionException.class)
            .hasRootCauseInstanceOf(NullPointerException.class)
            .hasRootCauseMessage("Tool policy returned a null stage");
        assertThatThrownBy(() -> join(nullApprovalDecision.admit(context())))
            .isInstanceOf(CompletionException.class)
            .hasRootCauseInstanceOf(NullPointerException.class)
            .hasRootCauseMessage("Approval provider returned no decision");
    }

    @Test
    void aPolicyCompletingAtTheOriginalDeadlineCannotGrantOrRequestNewApproval() {
        for (PolicyDecision policyDecision : java.util.List.of(
                PolicyDecision.allow("policy.allow", "allowed"),
                PolicyDecision.requireApproval("approval.required", "review", "write"))) {
            var now = new AtomicReference<>(NOW);
            var pending = new CompletableFuture<PolicyDecision>();
            var requested = new AtomicInteger();
            var gate = new ToolPolicyAdmissionGate(ignored -> pending.minimalCompletionStage(), request -> {
                requested.incrementAndGet();
                return CompletableFuture.completedFuture(approved(now.get()));
            }, Set.of(), advancingClock(now), () -> "approval_exact");
            CompletionStage<AdmissionDecision> decision = gate.admit(context());
            now.set(DEADLINE);
            pending.complete(policyDecision);

            assertThat(join(decision).outcome()).isEqualTo(AdmissionDecision.Outcome.REJECT);
            assertThat(join(decision).reasonCode()).isEqualTo("approval.expired");
            assertThat(requested).hasValue(0);
            assertThat(pending.isCancelled()).isFalse();
        }
    }

    @Test
    void cancellingAViewOfALatePolicyDoesNotCreateAnExpiredApproval() {
        var now = new AtomicReference<>(NOW);
        var pending = new CompletableFuture<PolicyDecision>();
        var requested = new AtomicInteger();
        var gate = new ToolPolicyAdmissionGate(ignored -> pending.minimalCompletionStage(), request -> {
            requested.incrementAndGet();
            return CompletableFuture.completedFuture(approved(now.get()));
        }, Set.of(), advancingClock(now), () -> "approval_exact");
        CompletionStage<AdmissionDecision> decision = gate.admit(context());
        // A CompletionStage may expose only a detached CompletableFuture view.
        // Cancelling that observer cannot be relied on to suppress later policy callbacks.
        assertThat(decision.toCompletableFuture().cancel(false)).isTrue();
        now.set(DEADLINE.plusSeconds(1));
        pending.complete(PolicyDecision.requireApproval("approval.required", "review", "write"));

        assertThat(join(decision).reasonCode()).isEqualTo("approval.expired");
        assertThat(requested).hasValue(0);
        assertThat(pending.isCancelled()).isFalse();
    }

    private static Clock advancingClock(AtomicReference<Instant> now) {
        return new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
    }

    private static ToolPolicyAdmissionGate gate(
            ToolExecutionPolicy policy,
            ApprovalProvider approvals, Set<String> capabilities) {
        return new ToolPolicyAdmissionGate(policy, approvals, capabilities, Clock.fixed(NOW, ZoneOffset.UTC), () -> "a"
                + "pproval_exact");
    }

    private static ToolAdmissionContext context() {
        Tool tool = Tool
            .builder("writeFile")
            .description("Write one file")
            .effect(EffectKind.WRITE)
            .timeout(Duration.ofSeconds(7))
            .synchronous((invocation, execution) -> ToolResult.success("written"))
            .build();
        Agent agent = Agent
            .builder()
            .id("coding-agent")
            .version("3.0.0")
            .instructions("Edit safely")
            .model(new ScriptedModel("model"))
            .tool(tool)
            .build();
        return new ToolAdmissionContext(RunId.of("run_1"), TurnId.of("turn_1"), agent,
                new ToolCall(ToolCallId.of("call_1"), "writeFile", "{\"path\":\"README.md\"}"), tool,
                Map.of("tenant", "example"), DEADLINE, (CancellationToken) () -> false);
    }

    private static ApprovalDecision approved(Instant decidedAt) {
        return new ApprovalDecision(ApprovalDecision.Outcome.APPROVED, "reviewer", "approved", decidedAt);
    }

    private static <T> T join(CompletionStage<T> stage) {
        return stage.toCompletableFuture().join();
    }
}
