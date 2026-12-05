package io.github.ohyusu.longo.governance.policy;

import java.util.Locale;
import io.github.ohyusu.longo.api.admission.ToolAdmissionContext;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.admission.ToolAdmissionGate;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import io.github.ohyusu.longo.governance.approval.ApprovalRequest;
import io.github.ohyusu.longo.governance.policy.PolicyDecision;
import io.github.ohyusu.longo.governance.policy.PolicyOutcome;
import io.github.ohyusu.longo.governance.policy.ToolExecutionPolicy;
import io.github.ohyusu.longo.governance.policy.ToolPolicyContext;
import io.github.ohyusu.longo.api.tool.ToolCall;
import java.time.Clock;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * Governance-owned composition of exact Tool policy and approval into the
 * Kernel's single non-effecting pre-dispatch gate.
 */
public final class ToolPolicyAdmissionGate implements ToolAdmissionGate {
    private final ToolExecutionPolicy policy;
    private final ApprovalProvider approvals;
    private final Set<String> grantedCapabilities;
    private final Clock clock;
    private final Supplier<String> approvalIds;

    /**
     * Creates a gate with UUID approval identities.
     *
     * @param policy exact Tool policy
     * @param approvals approval authority
     * @param grantedCapabilities capabilities granted to the run
     * @param clock governance decision clock
     */
    public ToolPolicyAdmissionGate(ToolExecutionPolicy policy, ApprovalProvider approvals,
            Set<String> grantedCapabilities, Clock clock) {
        this(policy, approvals, grantedCapabilities, clock, () -> "approval_" + UUID.randomUUID());
    }

    /**
     * Creates a gate with an explicit host-owned approval identity source.
     *
     * @param policy exact Tool policy
     * @param approvals approval authority
     * @param grantedCapabilities capabilities granted to the run
     * @param clock governance decision clock
     * @param approvalIds Host-owned approval identity source
     */
    public ToolPolicyAdmissionGate(ToolExecutionPolicy policy, ApprovalProvider approvals,
            Set<String> grantedCapabilities, Clock clock, Supplier<String> approvalIds) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.approvals = Objects.requireNonNull(approvals, "approvals");
        Objects.requireNonNull(grantedCapabilities, "grantedCapabilities");
        if (grantedCapabilities.size() > 4_096) {
            throw new IllegalArgumentException("grantedCapabilities must not exceed 4096 entries");
        }
        this.grantedCapabilities = Set.copyOf(new TreeSet<>(grantedCapabilities));
        this.clock = Objects.requireNonNull(clock, "clock");
        this.approvalIds = Objects.requireNonNull(approvalIds, "approvalIds");
    }

    @Override
    public CompletionStage<AdmissionDecision> admit(ToolAdmissionContext context) {
        Objects.requireNonNull(context, "context");
        context.cancellationToken().throwIfCancellationRequested();
        if (!clock.instant().isBefore(context.deadline())) {
            return CompletableFuture.completedFuture(AdmissionDecision.reject("approval.expired",
                    "Tool admission deadline elapsed"));
        }
        ToolCall call = context.call();
        CompletionStage<PolicyDecision> evaluated;
        try {
            evaluated = Objects.requireNonNull(policy.evaluate(
                            new ToolPolicyContext(context.agent().id(), context.agent().version(), context.runId(),
                                    context.turnId(), call, context.tool().spec(), context.tool().effectKind(),
                                    context.tool().timeout(), grantedCapabilities, context.requestMetadata())),
                    "Tool policy returned a null stage");
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        return evaluated.thenCompose(decision -> decide(context,
                Objects.requireNonNull(decision, "Tool policy returned no decision")));
    }

    private CompletionStage<AdmissionDecision> decide(ToolAdmissionContext context, PolicyDecision decision) {
        context.cancellationToken().throwIfCancellationRequested();
        // Policy evaluation can finish after the caller's observation has timed out.
        // Recheck at this new authority boundary before allowing or opening an approval.
        if (!clock.instant().isBefore(context.deadline())) {
            return CompletableFuture.completedFuture(AdmissionDecision.reject("approval.expired",
                    "Tool admission deadline elapsed"));
        }
        if (decision.outcome() == PolicyOutcome.ALLOW) {
            return CompletableFuture.completedFuture(AdmissionDecision.accept("tool.accepted", "Tool dispatch accepted"));
        }
        if (decision.outcome() == PolicyOutcome.DENY) {
            return CompletableFuture.completedFuture(AdmissionDecision.reject(decision.reasonCode(),
                    decision.explanation()));
        }
        ApprovalRequest request = new ApprovalRequest(approvalIds.get(), context.runId(), context.turnId(),
                context.call(), context.tool().spec(), context.tool().effectKind(), context.tool().timeout(),
                decision.approvalPolicy().orElseThrow(), context.deadline());
        CompletionStage<ApprovalDecision> requested;
        try {
            requested = Objects.requireNonNull(approvals.request(request), "Approval provider returned a null stage");
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
        return requested.thenApply(value -> resolve(context,
                Objects.requireNonNull(value, "Approval provider returned no decision")));
    }

    private AdmissionDecision resolve(ToolAdmissionContext context, ApprovalDecision decision) {
        context.cancellationToken().throwIfCancellationRequested();
        boolean expired =
                !clock.instant().isBefore(context.deadline()) || !decision.decidedAt().isBefore(context.deadline());
        ApprovalDecision.Outcome outcome = expired ? ApprovalDecision.Outcome.EXPIRED : decision.outcome();
        if (outcome == ApprovalDecision.Outcome.APPROVED) {
            return AdmissionDecision.accept("tool.accepted", "Tool dispatch accepted");
        }
        return AdmissionDecision.reject("approval." + outcome.name().toLowerCase(Locale.ROOT),
                decision.reason());
    }
}
