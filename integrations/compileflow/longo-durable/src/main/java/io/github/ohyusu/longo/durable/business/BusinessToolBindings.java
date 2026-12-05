package io.github.ohyusu.longo.durable.business;

import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.effect.DurableToolExecutor;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.BiConsumer;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.time.Duration;

/**
 * Four explicit application recovery contracts using the existing CF execution authority.
 * Authorization may only veto the frozen final invocation. Business identity never derives from RunId.
 */
public final class BusinessToolBindings {
    private BusinessToolBindings() {
    }

    /**
     * Repeatable read observations may differ; they are not mutually exclusive business receipts.
     *
     * @param tool exact resolved READ_ONLY Tool
     * @param implementationDigest immutable identity of the executable binding
     * @param retry CF recovery plan for repeating the read
     * @param reader executor producing the observation for each admitted attempt
     * @return the exact Tool binding with read-retry recovery
     * @throws IllegalArgumentException if the Tool is not READ_ONLY
     */
    public static DurableToolBinding readOnly(ResolvedTool tool, String implementationDigest, EffectRecoveryPlan retry,
            DurableToolExecutor reader) {
        if (tool.tool().effectKind() != EffectKind.READ_ONLY) {
            throw new IllegalArgumentException("Read recovery requires a READ_ONLY tool");
        }
        return DurableToolBinding.retry(tool, implementationDigest, retry, reader);
    }

    /**
     * Permanent target receipt or conditional-version authority. The executor must atomically bind
     * business mutation and receipt at the actual target; this factory cannot manufacture that guarantee.
     *
     * @param tool exact resolved Tool
     * @param implementationDigest immutable identity of the executable binding
     * @param recovery CF reconciliation plan for the original invocation
     * @param identity trusted mapping from final Tool input to a stable business operation
     * @param authorization current veto of new dispatch; proof-query authority remains target-owned
     * @param target original-operation execution and proof-query authority
     * @param verifiedConflict trusted callback invoked after a conflict proof matches the exact operation
     * @return a binding that reconciles the original operation against target-owned proof
     */
    public static DurableToolBinding permanentReceipt(ResolvedTool tool, String implementationDigest,
            EffectRecoveryPlan recovery, Function<ToolInvocation, BusinessOperation> identity,
            Predicate<BusinessOperation> authorization, BusinessTarget target,
            BiConsumer<ToolInvocation, BusinessProof> verifiedConflict) {
        return queryable(tool, implementationDigest, recovery, identity, authorization, target, verifiedConflict);
    }

    /**
     * Queryable remote operation. Query uses the original operation/handle and never starts another write.
     * Missing, expired, attempt-only or unverifiable proof remains UNKNOWN.
     *
     * @param tool exact resolved Tool
     * @param implementationDigest immutable identity of the executable binding
     * @param recovery CF reconciliation plan for the original invocation
     * @param identity trusted mapping from final Tool input to a stable business operation
     * @param authorization current veto of new dispatch; proof-query authority remains target-owned
     * @param target original-operation execution and proof-query authority
     * @param verifiedConflict trusted callback invoked after a conflict proof matches the exact operation
     * @return a binding with separate dispatch authorization and original-operation reconciliation
     */
    public static DurableToolBinding queryable(ResolvedTool tool, String implementationDigest,
            EffectRecoveryPlan recovery, Function<ToolInvocation, BusinessOperation> identity,
            Predicate<BusinessOperation> authorization, BusinessTarget target,
            BiConsumer<ToolInvocation, BusinessProof> verifiedConflict) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(authorization, "authorization");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(verifiedConflict, "verifiedConflict");
        return DurableToolBinding.reconcile(tool, implementationDigest, recovery,
                (invocation, attempt) -> {
                    BusinessOperation operation = Objects.requireNonNull(identity.apply(invocation), "operation");
                    if (!authorization.test(operation)) {
                        return ToolResult.terminalFailure("business.authorization_revoked",
                                "Business dispatch is no longer authorized");
                    }
                    return target.execute(operation, invocation, attempt);
                },
                (invocation, attempt) -> {
                    BusinessOperation operation = Objects.requireNonNull(identity.apply(invocation), "operation");
                    // Recovery authority is part of the frozen contract; revoking new writes does not destroy receipts.
                    BusinessProof proof = Objects.requireNonNull(target.query(operation, attempt), "proof");
                    // Validate exact identity before any control action.
                    var outcome = proof.reconcile(operation);
                    if (proof.kind() == BusinessProof.Kind.OPERATION_CONFLICT) {
                        verifiedConflict.accept(invocation, proof);
                    }
                    return outcome;
                });
    }

    /**
     * Unknown mutation outcomes require explicit external proof and are never automatically redispatched.
     *
     * @param tool exact resolved Tool
     * @param implementationDigest immutable identity of the executable binding
     * @param executor executor for the original admitted invocation
     * @return a binding whose uncertain effects require manual resolution
     */
    public static DurableToolBinding manual(ResolvedTool tool, String implementationDigest,
            DurableToolExecutor executor) {
        return DurableToolBinding.manual(tool, implementationDigest, executor);
    }

    /**
     * Explicitly weaker finite provider-idempotency contract. A durable application receipt fixes
     * the original key/intent/window; expiry forbids new calls and remains unverifiable. The target
     * must actually honor the declared retention. An already issued network request may arrive late.
     * Revoking a new dispatch never proves that the original operation did not execute; without a
     * verified original result, a revoked retry therefore remains UNKNOWN.
     *
     * @param tool exact resolved Tool
     * @param implementationDigest immutable identity of the executable binding
     * @param recovery CF retry plan bounded by the original provider window
     * @param identity trusted mapping from final Tool input to a stable business operation
     * @param authorization current veto checked before another provider dispatch
     * @param receipts application-owned authority retaining the original key, intent, window and result
     * @param guaranteedRetention provider-guaranteed retention, from one millisecond through 365 days
     * @param target provider call that honors the same operation key and declared retention
     * @param verifiedConflict trusted callback for conflicting verified operation results
     * @return a binding that reuses the original result or retries only within the retained window
     */
    public static DurableToolBinding finiteWindow(ResolvedTool tool, String implementationDigest,
            EffectRecoveryPlan recovery, Function<ToolInvocation, BusinessOperation> identity,
            Predicate<BusinessOperation> authorization, PostgresBusinessReceipts receipts, Duration guaranteedRetention,
            FiniteTarget target, BiConsumer<ToolInvocation, BusinessProof> verifiedConflict) {
        Objects.requireNonNull(receipts, "receipts");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(guaranteedRetention, "guaranteedRetention");
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(authorization, "authorization");
        Objects.requireNonNull(verifiedConflict, "verifiedConflict");
        return DurableToolBinding.retry(tool, implementationDigest, recovery, (invocation, attempt) -> {
            BusinessOperation operation = Objects.requireNonNull(identity.apply(invocation), "operation");
            BusinessProof old = receipts.query(operation);
            if (old.kind() == BusinessProof.Kind.OPERATION_CONFLICT) {
                verifiedConflict.accept(invocation, old);
                return ToolResult.unknown("business.proof_conflict", "Verified operation proofs conflict");
            }
            if (old.kind() == BusinessProof.Kind.OPERATION_RESULT) {
                return old.result().orElseThrow();
            }
            if (!authorization.test(operation)) {
                return ToolResult.unknown("business.authorization_revoked",
                        "New dispatch is no longer authorized; the original operation remains unresolved");
            }
            if (receipts.finiteRetryPermit(operation, guaranteedRetention).isEmpty()) {
                return ToolResult.unknown("business.idempotency_window_expired",
                        "The original provider window is closed; verify the original operation before another write");
            }
            String result = target.execute(operation, invocation, attempt);
            try {
                receipts.confirm(operation, result);
            } catch (PostgresBusinessReceipts.BusinessConflictException conflict) {
                BusinessProof proof = receipts.query(operation);
                if (proof.kind() == BusinessProof.Kind.OPERATION_CONFLICT) {
                    verifiedConflict.accept(invocation, proof);
                    return ToolResult.unknown("business.proof_conflict", "Verified operation proofs conflict");
                }
                throw conflict;
            }
            return ToolResult.success(result);
        });
    }

    /**
     * Trusted Host capability: uses CF's existing first-stop authority, never creates another scheduler.
     *
     * @param store original CF Run authority that owns failure-stop requests
     * @return a callback requesting failure for the invocation's Run after verified conflict;
     *         the request does not confirm physical termination
     */
    public static BiConsumer<ToolInvocation, BusinessProof> failRunOnConflict(DurableStore store) {
        Objects.requireNonNull(store, "store");
        return (invocation, proof) -> {
            if (proof.kind() != BusinessProof.Kind.OPERATION_CONFLICT) {
                throw new IllegalArgumentException("Only a verified operation conflict can request this stop");
            }
            store.requestFailure(
                    new DurableStore.FailureStopCommand(new ProcessRunId(invocation.runId().value()), "BUSINESS_PROOF",
                            "OPERATION_CONFLICT", "Verified business operation proofs conflict"));
        };
    }

    /**
     * Provider call whose idempotency guarantee is bounded by the original retained window.
     */
    @FunctionalInterface
    public interface FiniteTarget {
        /**
         * Invokes the provider with the unchanged business identity and final Tool input.
         *
         * @param operation original business key and exact intent
         * @param invocation final admitted Tool invocation
         * @param attempt current CF effect attempt; not a substitute for business authorization
         * @return exact provider result to retain as the application receipt
         */
        String execute(BusinessOperation operation, ToolInvocation invocation, DurableEffectContext attempt);
    }

    /**
     * Adapter-owned business authority, separate from CF leases and scheduling.
     */
    public interface BusinessTarget {
        /**
         * Dispatches the original operation after the binding's current authorization veto.
         *
         * @param operation exact application business identity
         * @param invocation final admitted Tool input
         * @param attempt current CF effect attempt
         * @return the observed result, preserving UNKNOWN when completion is not established
         */
        ToolResult execute(BusinessOperation operation, ToolInvocation invocation, DurableEffectContext attempt);

        /**
         * Queries existing target evidence without starting another business write.
         *
         * @param operation original business identity whose outcome is being recovered
         * @param attempt current CF recovery attempt
         * @return verified proof bound to that operation, or unresolved evidence when proof is unavailable
         */
        BusinessProof query(BusinessOperation operation, DurableEffectContext attempt);
    }
}
