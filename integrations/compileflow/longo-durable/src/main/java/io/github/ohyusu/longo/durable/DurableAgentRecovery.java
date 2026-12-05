package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import com.alibaba.compileflow.durable.api.DurableOperatorService;
import com.alibaba.compileflow.durable.api.command.EffectResolutionDecision;
import com.alibaba.compileflow.durable.api.command.ResolveEffectCommand;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.util.Map;
import java.util.Objects;

/**
 * Trusted Host translation of verified Tool results into the original CF operator protocol.
 *
 * <p>Obtain this borrowed capability from {@link DurableAgentHost#recovery()}. The Host must
 * authenticate the caller, authorize the original Run and business operation, verify the external
 * evidence and retain its audit correlation. This class never authenticates a callback, starts a
 * Tool, extends its deadline or invents proof that an operation did not happen. Callers cannot
 * submit an Agent continuation; the original native dispatch retained its exact request.</p>
 *
 * <p>Observation, Agent selection and CF resolution are recoverable stages, not one transaction.
 * A CF revision conflict may follow a retained valid observation. Retry the same verified result
 * against freshly inspected CF state; never turn that conflict into another business dispatch.
 * After retaining the observation, the current Run is checked again: an observed stop skips new
 * Agent selection. Source selection and CF stop are not one transaction. If they race after this
 * check, source preparation may already exist; CF still refuses to advance or reopen the stopped
 * Run. Neither a prepared candidate nor this method's return proves Agent adoption.</p>
 */
public final class DurableAgentRecovery {
    private final DurableOperatorService operator;
    private final DurableAgentProcessActions actions;

    DurableAgentRecovery(DurableOperatorService operator, DurableAgentProcessActions actions) {
        this.operator = Objects.requireNonNull(operator, "operator");
        this.actions = Objects.requireNonNull(actions, "actions");
    }

    /**
     * Inspects the final Tool identity and arguments retained before its native dispatch.
     * Payload access needs separate Host authorization from ordinary Run status access.
     * @param runId original Agent Run
     * @param effectId original native Tool Effect
     * @return exact final invocation, including any approved argument changes
     */
    public ToolInvocation toolInvocation(RunId runId, String effectId) {
        return inspectTool(runId, effectId).invocation();
    }

    /**
     * Reads the original final invocation together with its frozen deployment binding identity.
     * The Host independently authorizes payload access and resolves that exact binding; it must
     * never substitute a current same-named Tool or a latest-version business identity rule.
     * @param runId original Agent Run
     * @param effectId original native Tool Effect
     * @return original immutable material, without registering a new recovery authority
     */
    public ToolInspection inspectTool(RunId runId, String effectId) {
        requireRun(Objects.requireNonNull(runId, "runId"));
        return actions.recoveryInspection(runId, effectId);
    }

    /**
     * Original material read from the existing native-dispatch evidence.
     * @param bindingDigest exact deployment identity retained before dispatch
     * @param invocation exact final approved Tool invocation
     */
    public record ToolInspection(String bindingDigest, ToolInvocation invocation) {
        /** Validates identity shape, without authenticating access to its payload. */
        public ToolInspection {
            bindingDigest = DurableBindingIdentities.requireDigest(bindingDigest, "bindingDigest");
            invocation = Objects.requireNonNull(invocation, "invocation");
        }

        @Override
        public String toString() {
            return "ToolInspection[redacted]";
        }
    }

    /**
     * Retains a verified result and submits its typed continuation to the existing CF operator.
     * UNKNOWN is never completion proof. Identical retries reuse the original observation and
     * selection; conflicting results fail without replacing them. CF owns the final revision
     * check and preserves any committed termination and sealed publication. A known Tool failure
     * is a completed native Effect carrying a failed business result; CONFIRM_SUCCEEDED does not
     * turn that business failure into success.
     * @param resolution authenticated Host decision bound to the inspected original invocation
     * @return current owning Run; this does not assert that the Agent adopted or continued
     */
    public ProcessRun confirmToolResult(ToolResultResolution resolution) {
        return confirmToolResult(resolution, () -> {});
    }

    /**
     * Confirms original evidence with a borrowed Host authorization check at mutation boundaries.
     * A failed check stops further mutations; it cannot roll back a fact already committed before
     * revocation or a lost response. The callback must be bounded and must not mutate business state.
     * @param resolution authenticated original Tool result and native revision
     * @param requireAuthority throws when current original-Run or resource authority is unavailable
     * @return current native Run, without asserting business success or Agent adoption
     */
    public ProcessRun confirmToolResult(ToolResultResolution resolution, Runnable requireAuthority) {
        ToolResultResolution value = Objects.requireNonNull(resolution, "resolution");
        Objects.requireNonNull(requireAuthority, "requireAuthority").run();
        ProcessRun run = requireRun(value.invocation().runId());
        requireAuthority.run();
        var result = actions.confirmToolResult(value.invocation(), value.effectId(), value.result(), () -> {
            ProcessRun current = requireRun(value.invocation().runId());
            requireAuthority.run();
            return !current.status().isTerminal() && current.termination() == null;
        }, requireAuthority);
        requireAuthority.run();
        ProcessRun resolved = operator.resolveEffect(new ResolveEffectCommand(run.runId(), value.effectId(),
                value.expectedReviewRevision(), EffectResolutionDecision.CONFIRM_SUCCEEDED,
                Map.of("continuation", result), value.actor(), value.reason(), value.auditContextId()));
        requireAuthority.run();
        return resolved;
    }

    private ProcessRun requireRun(RunId runId) {
        return operator.getRun(new ProcessRunId(runId.value()))
                .orElseThrow(() -> new IllegalStateException("Original Run is not available"));
    }

    /**
     * Verified original Tool evidence and the observed CF review revision.
     * Construction validates shape; it does not authenticate the evidence or actor.
     * @param invocation exact final invocation obtained through authorized inspection
     * @param effectId original native Tool Effect
     * @param expectedReviewRevision observed CF occurrence authority revision
     * @param result verified known original-operation result
     * @param actor authenticated Host principal
     * @param reason bounded audit reason
     * @param auditContextId external audit correlation, or null
     */
    public record ToolResultResolution(ToolInvocation invocation, String effectId, long expectedReviewRevision,
            ToolResult result, AuditPrincipal actor, String reason, String auditContextId) {
        public ToolResultResolution {
            invocation = Objects.requireNonNull(invocation, "invocation");
            result = Objects.requireNonNull(result, "result");
            if (result.outcome() == ToolResult.Outcome.UNKNOWN) {
                throw new IllegalArgumentException("UNKNOWN is not original Tool completion evidence");
            }
            var metadata = new ResolveEffectCommand(new ProcessRunId(invocation.runId().value()), effectId,
                    expectedReviewRevision, EffectResolutionDecision.CONFIRM_SUCCEEDED, Map.of(), actor,
                    reason, auditContextId);
            effectId = metadata.effectId();
            actor = metadata.actor();
            reason = metadata.reason();
            auditContextId = metadata.auditContextId();
        }
    }
}
