package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.PreparedSourceContext;
import io.github.ohyusu.longo.harness.step.StepSourceEvidence;
import java.util.List;
import java.util.Map;
import java.util.Set;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import java.util.Optional;
import java.util.Objects;

/**
 * First-party composition boundary; this is not a public Tool or lease extension SPI.
 */
public interface DurableAgentManagedRuntime {
    /** Optional original Child controller for the fixed Managed graph. @hidden */
    default Optional<io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority> childController(){return Optional.empty();}

    /** Optional trusted Context controller; absent bindings keep the original process unchanged. @hidden */
    default Optional<DurableContextControllerAuthority>
            contextController() { return Optional.empty(); }

    /**
     * The verified request is invalid or the current target definitively refused preparation. This says nothing about
     * earlier occurrences of the same business operation. Only the prepare boundary may reduce it
     * to the existing terminal admission rejection; uncertainty and missing evidence must not use it.
     */
    final class PreparationRejected extends RuntimeException {
        private static final long serialVersionUID = 1L;
        /** Definitive preparation refusal before dispatch. */
        public enum Reason {
            /** The verified original request lacks a valid operation identity. */
            INVALID_REQUEST,
            /** The target authority denied this preparation. */
            DENIED,
            /** This preparation conflicts with the original target request. */
            CONFLICT
        }
        /**
         * The exact preparation refusal classification.
         *
         * @serial definitive refusal reason retained by this exception
         */
        private final Reason reason;

        /**
         * Creates a rejection from a definitive preparation refusal.
         *
         * @param reason the definitive refusal classification
         */
        public PreparationRejected(Reason reason) {
            super(switch (Objects.requireNonNull(reason, "reason")) {
                case INVALID_REQUEST -> "Original request lacks a valid business key";
                case DENIED -> "Target authority denied this preparation";
                case CONFLICT -> "This preparation conflicts with the original target request";
            });
            this.reason = reason;
        }

        /**
         * Returns the classified preparation refusal.
         *
         * @return the original refusal reason
         */
        public Reason reason() { return reason; }
        /**
         * Returns the machine-readable code for this refusal.
         *
         * @return the preparation refusal diagnostic code
         */
        public String reasonCode() {
            return switch (reason) {
                case INVALID_REQUEST -> "tool-preparation.invalid-request";
                case DENIED -> "tool-preparation.denied";
                case CONFLICT -> "tool-preparation.conflict";
            };
        }
    }

    /**
     * Preview paths have no strong-write preparation or adoption claim.
     */
    DurableAgentManagedRuntime PREVIEW = new DurableAgentManagedRuntime() {
    };

    /**
     * Prepares a source proposal for this exact materialization. This hook does not adopt it:
     * the original selected-result transaction owns any revision or current-source decision.
     * The default preserves the original source-free request.
     */
    default PreparedSourceContext materializationSources(
            DurableAgentFrame frame, String effectId,
            HarnessStepContext original) {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(effectId, "effectId");
        return new PreparedSourceContext(original, List.of(),
                StepSourceEvidence.NONE);
    }

    /**
     * Checks current trusted handles immediately before an external adapter call, without changing old evidence.
     *
     * @param frame the exact pending Agent frame
     * @param actual the current Effect invocation context
     */
    default void beforeExternalInvocation(DurableAgentFrame frame, DurableEffectContext actual) {}

    /** Internal original-frame dispatch seam; defaults preserve the exact registered executor. @hidden */
    default ToolResult dispatchTool(DurableAgentFrame frame, DurableToolBinding binding,
            ToolInvocation invocation, DurableEffectContext context) {
        return binding.executor().execute(invocation, context);
    }

    /** Known refusal before a new adapter entry; never means a past remote effect did not happen. */
    final class ExecutionRefused extends RuntimeException {
        private static final long serialVersionUID=1L;
        private final String reasonCode;
        public ExecutionRefused(String reasonCode) {
            super(reasonCode);
            if (!reasonCodes().contains(reasonCode))
                throw new IllegalArgumentException("Unknown execution refusal");
            this.reasonCode=reasonCode;
        }
        public String reasonCode(){return reasonCode;}
        /** Closed known-refusal classifications; never use these for SQL or provenance uncertainty. */
        public static List<String> reasonCodes() {
            return List.of("release.execution-revoked", "release.review-expired", "release.review-not-yet-valid", "budget.duration",
                    "context.source-invalidated", "context.candidate-expired", "context.selection-mismatch",
                    "context.revision-conflict", "context.adoption-capacity", "context.step-closed",
                    "memory.source-invalidated", "memory.use-forbidden", "memory.scope-closed",
                    "memory.provenance-unavailable", "memory.source-closure-capacity", "memory.revision-conflict",
                    "memory.capacity-exceeded", "child.work-unsettled", "child.source-unavailable",
                    "read.resource-forbidden");
        }
    }

    /** New adapter admission only. Receipt reading/reconciliation uses the original verification hook. */
    default void beforeNewExternalInvocation(DurableAgentFrame frame,DurableEffectContext actual) {
        beforeExternalInvocation(frame,actual);
    }

    /** Precomputed immutable continuations; construction performs no authority decision. */
    record ResultSelection(DurableAgentContinuation input,String effectId,String operation,String observationRef,
            DurableAgentFrame observed,String allowRef,Map<String,String> stopRefs,String successFrameRef) {
        public ResultSelection {
            Objects.requireNonNull(input);Objects.requireNonNull(effectId);Objects.requireNonNull(operation);
            Objects.requireNonNull(observed);Objects.requireNonNull(observationRef);Objects.requireNonNull(allowRef);
            stopRefs=Map.copyOf(stopRefs);
            if(successFrameRef!=null)successFrameRef=io.github.ohyusu.longo.durable.evidence.EvidenceDigests.require(successFrameRef);
            if(!stopRefs.keySet().equals(Set.copyOf(ExecutionRefused.reasonCodes())))
                throw new IllegalArgumentException("Closed STOP candidates required");
        }
    }

    /** Whether this original Run requires selection; shared runtime capabilities do not grant it. */
    default boolean resultSelectionEnabled(DurableAgentFrame originalInput) {
        Objects.requireNonNull(originalInput, "originalInput");
        return false;
    }

    /** Selects and records the winner atomically in the original source DB; empty preserves non-managed behavior. */
    default Optional<String> selectResult(ResultSelection selection){return Optional.empty();}

    /** Validates historical original selection proof, without consulting current eligibility. */
    default void verifyResult(DurableAgentContinuation input,String effectId,String operation,String resultRef) {}

    /**
     * Captures and retains only a new native materialization before its observation receipt exists.
     *
     * @param input the pending materialization continuation
     * @param effectId the stable materialization Effect identity
     * @param observed the newly materialized native frame
     * @param actual the current Effect invocation context
     * @return the retained materialization reference, or empty when this runtime supplies no such evidence
     */
    default Optional<String> captureMaterialization(DurableAgentContinuation input, String effectId,
            DurableAgentFrame observed, DurableEffectContext actual) {
        return Optional.empty();
    }

    /**
     * Checks the immutable original on first use, receipt replay and cached-result replay; never captures anew.
     *
     * @param input the original materialization continuation
     * @param effectId the original materialization Effect identity
     * @param observationRef the immutable original observation reference
     * @param original the retained native observation
     */
    default void verifyMaterialization(DurableAgentContinuation input, String effectId, String observationRef,
            DurableAgentProcessActions.Observation original) {}

    /**
     * Strong first-party bindings require exact preparation and native approval.
     *
     * @param binding the exact Tool binding
     * @return whether the binding requires managed preparation and approval
     */
    default boolean requiresApproval(DurableToolBinding binding) {
        return false;
    }

    /**
     * Validates and durably freezes exact PreparedCall bytes before the Wait is created.
     * The frame already contains the approval deadline and reserved interaction ordinal.
     * An implementation supporting a strong binding must fail if preparation is unavailable.
     * Only an invalid verified request or a definitive target refusal may throw {@link PreparationRejected}; ordinary failures
     * retain their uncertainty and never become a known rejection.
     *
     * @param pending the frame with its reserved approval interaction and deadline
     * @param binding the exact Tool binding
     * @param sourceCall the original Tool call being prepared
     * @param preparation the current preparation Effect context
     * @return the frozen PreparedCall reference, or empty when preparation is unsupported
     * @throws PreparationRejected if a verified request is invalid or the target definitively refuses preparation
     */
    default Optional<String> prepare(DurableAgentFrame pending, DurableToolBinding binding, ToolCall sourceCall,
            DurableEffectContext preparation) {
        return Optional.empty();
    }

    /**
     * Idempotently joins the saved native observation to its exact original Interaction/P.
     * Called on first adoption and replay, including before returning a cached result.
     * Implementations complete their local transaction before any target-authority I/O.
     *
     * @param pending the original approval continuation
     * @param frame the exact frame containing the prepared approval request
     * @param approvalEffectId the stable approval-adoption Effect identity
     * @param originalObservationRef the immutable original approval observation reference
     * @param observation the saved approval decision and committed Wait metadata
     */
    default void adopted(DurableAgentContinuation pending, DurableAgentFrame frame, String approvalEffectId,
            String originalObservationRef, DurableAgentProcessActions.ApprovalObservation observation) {}
}
