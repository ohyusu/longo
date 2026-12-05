package io.github.ohyusu.longo.durable.business;

import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.material.BusinessReceipt;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import java.util.Objects;
import java.util.Optional;

/**
 * Verified adapter evidence; an attempt failure is never an operation-wide non-execution proof.
 * Constructing this value does not authenticate evidence supplied by an untrusted caller.
 *
 * @param operation exact business operation to which the evidence belongs
 * @param kind scope and conclusion of the verified evidence
 * @param result known result present only for {@link Kind#OPERATION_RESULT}
 * @param receipt optional permanent target evidence, independent of handler success
 */
public record BusinessProof(BusinessOperation operation, Kind kind, Optional<ToolResult> result,
        Optional<BusinessReceipt> receipt) {
    /**
     * Rejects inconsistent result presence and UNKNOWN values presented as completion proof.
     *
     * @param operation original business identity and intent
     * @param kind verified evidence classification
     * @param result completion result, present exactly for OPERATION_RESULT
     * @throws IllegalArgumentException if the result disagrees with its kind or has UNKNOWN outcome
     */
    public BusinessProof {
        operation = Objects.requireNonNull(operation, "operation");
        kind = Objects.requireNonNull(kind, "kind");
        result = Objects.requireNonNull(result, "result");
        receipt = Objects.requireNonNull(receipt, "receipt");
        if ((kind == Kind.OPERATION_RESULT) != result.isPresent()) {
            throw new IllegalArgumentException("Only an operation result carries a result");
        }
        if (result.isPresent() && result.get().outcome() == ToolResult.Outcome.UNKNOWN) {
            throw new IllegalArgumentException("An unknown result is not operation completion proof");
        }
        if (receipt.isPresent()) {
            BusinessReceipt original = receipt.orElseThrow();
            if (kind != Kind.OPERATION_RESULT || !operation.equals(original.operation()))
                throw new IllegalArgumentException("Receipt belongs to a different operation or proof kind");
            original.requireResult(result.orElseThrow());
        }
    }

    /**
     * Creates completion proof from an already verified original-operation result.
     *
     * @param operation exact original business identity
     * @param result verified result whose outcome is known
     * @return immutable operation-result proof
     * @throws IllegalArgumentException if the result has UNKNOWN outcome
     */
    public static BusinessProof result(BusinessOperation operation, ToolResult result) {
        return new BusinessProof(operation, Kind.OPERATION_RESULT, Optional.of(result), Optional.empty());
    }

    /** Original typed target receipt; neither construction nor handler success authenticates its provenance. */
    public static BusinessProof result(BusinessReceipt receipt) {
        Objects.requireNonNull(receipt, "receipt");
        return new BusinessProof(receipt.operation(), Kind.OPERATION_RESULT, Optional.of(receipt.result()), Optional.of(receipt));
    }

    /**
     * Creates evidence that carries no completion result.
     *
     * @param operation exact original business identity
     * @param kind evidence classification other than OPERATION_RESULT
     * @return proof retaining that identity and classification without a result
     * @throws IllegalArgumentException if the kind requires a completion result
     */
    public static BusinessProof unresolved(BusinessOperation operation, Kind kind) {
        return new BusinessProof(operation, kind, Optional.empty(), Optional.empty());
    }

    /**
     * Checks the original binding before lowering trusted proof to the existing CF recovery algebra.
     *
     * @param expected original business identity of the invocation being reconciled
     * @return the corresponding CF outcome; conflicting, attempt-only or unavailable proof remains UNKNOWN
     * @throws IllegalArgumentException if the proof belongs to a different operation
     */
    public EffectReconcileOutcome<ToolResult> reconcile(BusinessOperation expected) {
        if (!operation.equals(expected)) {
            throw new IllegalArgumentException("Proof does not belong to the exact business operation");
        }
        return switch (kind) {
            case OPERATION_RESULT -> EffectReconcileOutcome.confirmed(result.orElseThrow());
            case OPERATION_NOT_EXECUTED -> EffectReconcileOutcome.notExecuted();
            // Conflicting completion proofs cannot establish a single original operation outcome.
            // The binding's verified-conflict callback separately requests the owning Run to stop.
            case OPERATION_CONFLICT, ATTEMPT_NOT_EXECUTED, UNKNOWN, UNVERIFIABLE -> EffectReconcileOutcome.unknown();
        };
    }

    /**
     * Scope and conclusion of evidence about an original business operation.
     */
    public enum Kind {
        /**
         * Verified original-operation result with a known outcome.
         */
        OPERATION_RESULT,
        /**
         * Operation-wide proof of non-execution; evidence about one attempt is insufficient.
         */
        OPERATION_NOT_EXECUTED,
        /**
         * Verified operation proofs conflict, so automatic replay must remain blocked.
         */
        OPERATION_CONFLICT,
        /**
         * One attempt did not execute; the original operation may still have executed elsewhere.
         */
        ATTEMPT_NOT_EXECUTED,
        /**
         * The original operation outcome has not been established.
         */
        UNKNOWN,
        /**
         * Required original-operation proof cannot currently be verified.
         */
        UNVERIFIABLE
    }
}
