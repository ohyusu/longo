package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.protocol.DurableAgentInteractions;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.LinkedHashMap;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import io.github.ohyusu.longo.durable.admission.DurableQuestionAnswer;
import io.github.ohyusu.longo.durable.admission.DurableQuestionRequest;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalRequest;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolInspection;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation.Route;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservations;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.BiFunction;
import java.time.ZoneOffset;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;

/**
 * Process-facing business boundaries. Only compact references cross the Durable serializer.
 * Each observation is saved before reduction, so an acknowledgement loss can be reconciled.
 */
public final class DurableAgentProcessActions {
    /**
     * Bean name referenced by the Durable Agent process definition.
     */
    public static final String BEAN_NAME = "compileflowDurableAgentActions";
    private static final EffectRecoveryPlan RECEIPT_RECOVERY =
            EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(100), Duration.ofSeconds(30));
    private final DurableAgentActionBridge operations;
    private final DurableAgentDeploymentSource deployments;
    private final DurableEvidenceStore store;
    private final EvidenceDocuments documents;
    private final Clock clock;
    private final DurableAgentManagedRuntime managed;

    /**
     * Creates process actions without managed preparation or adoption hooks.
     *
     * @param deployments the exact admitted deployment resolver
     * @param store the tenant-scoped immutable business evidence store
     * @param clock the time source for dispatch bounds and observations
     */
    public DurableAgentProcessActions(DurableAgentDeploymentSource deployments, DurableEvidenceStore store, Clock clock) {
        this(deployments, store, clock, new EvidenceDocuments(store), DurableAgentManagedRuntime.PREVIEW);
    }

    /**
     * Creates process actions with first-party managed materialization and approval hooks.
     *
     * @param deployments the exact admitted deployment resolver
     * @param store the tenant-scoped immutable business evidence store
     * @param clock the time source for dispatch bounds and observations
     * @param managed the first-party preparation, evidence-verification and adoption boundary
     */
    public DurableAgentProcessActions(DurableAgentDeploymentSource deployments, DurableEvidenceStore store, Clock clock,
            DurableAgentManagedRuntime managed) {
        this(deployments, store, clock, new EvidenceDocuments(store), managed);
    }

    private DurableAgentProcessActions(DurableAgentDeploymentSource deployments, DurableEvidenceStore store, Clock clock,
            EvidenceDocuments documents, DurableAgentManagedRuntime managed) {
        this.deployments = Objects.requireNonNull(deployments, "deployments");
        this.managed = Objects.requireNonNull(managed, "managed");
        this.operations = new DurableAgentActionBridge(deployments, clock, managed);
        this.store = Objects.requireNonNull(store, "store");
        this.documents = documents;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Stores the initial frame and creates its first Step continuation.
     *
     * @param frame the initial immutable Agent frame
     * @return a STEP continuation referencing the retained frame
     */
    public DurableAgentContinuation initial(DurableAgentFrame frame) {
        return checkpoint(frame, Route.STEP, RECEIPT_RECOVERY);
    }

    /**
     * Loads the exact retained frame and verifies its Agent Run identity.
     *
     * @param continuation the continuation carrying the frame reference and Run identity
     * @return the decoded frame belonging to that Run
     */
    public DurableAgentFrame frame(DurableAgentContinuation continuation) {
        DurableAgentFrame frame = documents.read(continuation.frameRef(), DurableAgentFrame.class);
        if (!frame.agentRunId().equals(continuation.runId())) {
            throw new IllegalStateException("Evidence belongs to a different Agent Run");
        }
        return frame;
    }

    /**
     * Materializes and admits the next Step, retaining its observation before reduction.
     *
     * @param input the STEP continuation
     * @param effectId the stable materialization Effect identity
     * @return the retained or newly reduced continuation
     */
    public DurableAgentContinuation materialize(DurableAgentContinuation input, String effectId) {
        return execute(input, effectId, Route.STEP, "materialize",
                frame -> operations.materializeStep(operations.prepareStep(frame), effectId),
                DurableAgentProcessActions::afterMaterialization);
    }

    /**
     * Recovers materialization from retained evidence without dispatching it again.
     *
     * @param input the original STEP continuation
     * @param effectId the original materialization Effect identity
     * @return the confirmed continuation, or an unknown outcome when evidence is absent
     */
    public EffectReconcileOutcome<DurableAgentContinuation> reconcileMaterialize(DurableAgentContinuation input,
            String effectId) {
        return reconcile(input, effectId, Route.STEP, "materialize", DurableAgentProcessActions::afterMaterialization,
                EffectReconcileOutcome.StillUnknown::new);
    }

    /**
     * Invokes the pinned Provider boundary or reuses its retained result.
     *
     * @param input the PROVIDER continuation
     * @param effectId the stable Provider Effect identity
     * @return the continuation reduced from the original Provider observation
     */
    public DurableAgentContinuation provider(DurableAgentContinuation input, String effectId) {
        return execute(input, effectId, Route.PROVIDER, "provider", frame -> operations.invokeProvider(frame, effectId), (
                                                                                                                                 reducer,
                                                                                                                                 frame
                                                                                                                         ) -> reducer.route(reducer.operations.reduceProvider(
                frame)));
    }

    /**
     * Reconciles the Provider occurrence using retained evidence and its explicit recovery policy.
     *
     * @param input the original PROVIDER continuation
     * @param effectId the original Provider Effect identity
     * @return a confirmed continuation, proof of non-execution, or an unresolved outcome
     */
    public EffectReconcileOutcome<DurableAgentContinuation> reconcileProvider(DurableAgentContinuation input,
            String effectId) {
        return reconcile(input, effectId, Route.PROVIDER, "provider", (reducer, frame) -> reducer.route(reducer.operations.reduceProvider(
                frame)), () -> operations.providerRecoveryPlan(frame(input)).mode() == EffectRecoveryPlan.Mode.RECONCILE
                ? operations.reconcileProvider(frame(input), effectId)
                : new EffectReconcileOutcome.StillUnknown<>());
    }

    /**
     * Evaluates Tool-batch admission and records its observation before reduction.
     *
     * @param input the ADMISSION continuation
     * @param effectId the stable admission Effect identity
     * @return the retained or newly reduced continuation
     */
    public DurableAgentContinuation admission(DurableAgentContinuation input, String effectId) {
        return execute(input, effectId, Route.ADMISSION, "admission",
                frame -> operations.admitToolBatch(frame, effectId), DurableAgentProcessActions::route);
    }

    /**
     * Replays retained admission evidence; an absent receipt remains unknown.
     *
     * @param input the original ADMISSION continuation
     * @param effectId the original admission Effect identity
     * @return the confirmed continuation or an unknown outcome
     */
    public EffectReconcileOutcome<DurableAgentContinuation> reconcileAdmission(DurableAgentContinuation input,
            String effectId) {
        return reconcile(input, effectId, Route.ADMISSION, "admission", DurableAgentProcessActions::route,
                EffectReconcileOutcome.StillUnknown::new);
    }

    /**
     * Invokes the current Tool boundary or reuses its retained observation.
     *
     * @param input the TOOL continuation
     * @param effectId the stable Tool Effect identity
     * @return the continuation reduced from the original Tool observation
     */
    public DurableAgentContinuation tool(DurableAgentContinuation input, String effectId) {
        retainToolRecoveryInput(input, effectId);
        return execute(input, effectId, Route.TOOL, "tool", frame -> operations.executeTool(frame, effectId), (reducer,
                                                                                                                      frame
                                                                                                              ) -> reducer.route(reducer.operations.acceptTool(
                frame)));
    }

    /**
     * Reads the exact Tool invocation retained by its original native dispatch.
     * This is evidence inspection, not new execution authority.
     * @param runId original Agent Run
     * @param effectId original native Tool Effect
     * @return immutable final invocation
     * @hidden
     */
    public ToolInvocation recoveryInvocation(RunId runId, String effectId) {
        return recoveryInspection(runId, effectId).invocation();
    }

    /**
     * Reads the original deployment identity and invocation from the same retained request.
     * @param runId original Agent Run
     * @param effectId original native Tool Effect
     * @return exact retained binding and final invocation
     * @hidden
     */
    public ToolInspection recoveryInspection(RunId runId, String effectId) {
        DurableAgentFrame original = frame(toolRecoveryInput(runId, effectId));
        return new ToolInspection(original.bindingDigest(), operations.toolInvocation(original));
    }

    /**
     * Lowers trusted original Tool evidence through the existing observation and selection protocol.
     * An observed stop retains facts and returns a deterministic candidate without new selection.
     * The source preparation and native stop authorities remain separate recoverable stages.
     * @param invocation exact previously inspected invocation
     * @param effectId original native Tool Effect
     * @param verifiedResult authenticated and correlated original-operation result
     * @param allowSelection fresh native-state check immediately before preparing new selection
     * @return typed native Effect result for revision-fenced operator resolution
     * @hidden
     */
    public DurableAgentContinuation confirmToolResult(ToolInvocation invocation, String effectId,
            ToolResult verifiedResult, BooleanSupplier allowSelection) {
        return confirmToolResult(invocation, effectId, verifiedResult, allowSelection, () -> {});
    }

    /**
     * Rechecks borrowed Host authority before retaining an observation or a new selection.
     * @param invocation exact original invocation
     * @param effectId original native Tool Effect
     * @param verifiedResult authenticated original-operation result
     * @param allowSelection fresh original native-stop check
     * @param requireAuthority current Host authorization check, throwing on denial or unavailability
     * @return original typed continuation
     * @hidden
     */
    public DurableAgentContinuation confirmToolResult(ToolInvocation invocation, String effectId,
            ToolResult verifiedResult, BooleanSupplier allowSelection, Runnable requireAuthority) {
        Objects.requireNonNull(invocation, "invocation");
        Objects.requireNonNull(requireAuthority, "requireAuthority").run();
        Objects.requireNonNull(allowSelection, "allowSelection");
        DurableAgentContinuation input = toolRecoveryInput(invocation.runId(), effectId);
        DurableAgentFrame original = frame(input);
        if (!operations.toolInvocation(original).equals(invocation)) {
            throw new IllegalArgumentException("Tool evidence belongs to another original invocation");
        }
        DurableAgentFrame observed = operations.confirmedToolResult(original, verifiedResult);
        Optional<String> receipt = store.receipt(input.runId(), effectId, "tool", input.frameRef());
        requireAuthority.run();
        if (receipt.isEmpty()) {
            try {
                confirm(input, effectId, "tool", observed);
            } catch (RuntimeException failure) {
                // A concurrent original confirmation may have won, including a lost storage ACK.
                try {
                    if (store.receipt(input.runId(), effectId, "tool", input.frameRef()).isEmpty()) {
                        throw failure;
                    }
                } catch (RuntimeException readFailure) {
                    if (readFailure != failure) failure.addSuppressed(readFailure);
                    throw failure;
                }
            }
            receipt = store.receipt(input.runId(), effectId, "tool", input.frameRef());
        }
        Observation winner = readReceipt(input, effectId, "tool",
                receipt.orElseThrow(() -> new IllegalStateException("Original Tool observation is unavailable")));
        if (!winner.frame().currentToolResult().equals(observed.currentToolResult())) {
            throw new IllegalStateException("Verified Tool result conflicts with the original observation");
        }
        Optional<DurableAgentContinuation> selected = result(input, effectId, "tool");
        requireAuthority.run();
        if (selected.isPresent()) return selected.orElseThrow();
        DurableAgentContinuation reduced = reduceObservation(winner,
                (reducer, value) -> reducer.route(reducer.operations.acceptTool(value)));
        boolean select = allowSelection.getAsBoolean();
        requireAuthority.run();
        return select ? confirmResult(input, effectId, "tool", reduced) : reduced;
    }

    private void retainToolRecoveryInput(DurableAgentContinuation input, String effectId) {
        requireRoute(input, Route.TOOL);
        // Pure action tests may run without a worker. Only an actual native dispatch creates
        // an operator-recoverable request; a callback cannot register or replace this index.
        Optional<EffectInvocation> nativeAttempt = EffectInvocation.current();
        if (nativeAttempt.isEmpty()) return;
        EffectInvocation actual = nativeAttempt.orElseThrow();
        if (!actual.runId().equals(input.runId()) || !actual.effectId().equals(effectId)
                || !"DISPATCH".equals(actual.operation())) {
            throw new IllegalArgumentException("Tool request does not belong to the original native dispatch");
        }
        var request = new ToolRecoveryRequest(effectId, input);
        store.confirm(input.runId(), effectId, "tool:request", toolRecoveryKey(input.runId(), effectId),
                documents.save(request));
    }

    private DurableAgentContinuation toolRecoveryInput(RunId runId, String effectId) {
        String owner = Objects.requireNonNull(runId, "runId").value();
        String key = toolRecoveryKey(owner, effectId);
        String ref = store.receipt(owner, effectId, "tool:request", key)
                .orElseThrow(() -> new IllegalStateException("No original native Tool request is retained"));
        ToolRecoveryRequest request = documents.read(ref, ToolRecoveryRequest.class);
        if (!effectId.equals(request.effectId()) || !owner.equals(request.input().runId())) {
            throw new IllegalStateException("Tool request evidence belongs to another native occurrence");
        }
        requireRoute(request.input(), Route.TOOL);
        frame(request.input());
        return request.input();
    }

    private static String toolRecoveryKey(String runId, String effectId) {
        UUID.fromString(runId);
        if (!UUID.fromString(Objects.requireNonNull(effectId, "effectId")).toString().equals(effectId)) {
            throw new IllegalArgumentException("Expected a canonical native Effect UUID");
        }
        return EvidenceDigests.sha256((runId + "\n" + effectId).getBytes(StandardCharsets.UTF_8));
    }

    /** Immutable original-dispatch index in the existing evidence store. @hidden */
    public record ToolRecoveryRequest(String effectId, DurableAgentContinuation input) {
        public ToolRecoveryRequest {
            Objects.requireNonNull(input, "input");
            toolRecoveryKey(input.runId(), effectId);
            if (!Route.TOOL.name().equals(input.route())) {
                throw new IllegalArgumentException("Tool recovery requires the original TOOL continuation");
            }
        }
    }

    /**
     * Reconciles the Tool occurrence using retained evidence and its explicit recovery policy.
     *
     * @param input the original TOOL continuation
     * @param effectId the original Tool Effect identity
     * @return a confirmed continuation, proof of non-execution, or an unresolved outcome
     */
    public EffectReconcileOutcome<DurableAgentContinuation> reconcileTool(DurableAgentContinuation input,
            String effectId) {
        return reconcile(input, effectId, Route.TOOL, "tool", (reducer, frame) -> reducer.route(reducer.operations.acceptTool(
                frame)), () -> operations.recoveryPlan(frame(input)).mode() == EffectRecoveryPlan.Mode.RECONCILE
                ? operations.reconcileTool(frame(input), effectId)
                : new EffectReconcileOutcome.StillUnknown<>());
    }

    /**
     * Runs finalization and retains its observation before reducing the next route.
     *
     * @param input the FINALIZATION continuation
     * @param effectId the stable finalization Effect identity
     * @return the retained or newly reduced continuation
     */
    public DurableAgentContinuation finalization(DurableAgentContinuation input, String effectId) {
        return execute(input, effectId, Route.FINALIZATION, "finalization", frame -> operations.invokeFinalization(frame,
                effectId), (reducer, frame) -> reducer.route(reducer.operations.reduceFinalization(frame)));
    }

    /**
     * Recovers finalization from retained evidence without dispatching it again.
     *
     * @param input the original FINALIZATION continuation
     * @param effectId the original finalization Effect identity
     * @return the confirmed continuation or an unknown outcome
     */
    public EffectReconcileOutcome<DurableAgentContinuation> reconcileFinalization(DurableAgentContinuation input,
            String effectId) {
        return reconcile(input, effectId, Route.FINALIZATION, "finalization",
                (reducer, frame) -> reducer.route(reducer.operations.reduceFinalization(frame)),
                EffectReconcileOutcome.StillUnknown::new);
    }

    /**
     * Consumes an already committed Wait decision; no external business operation is dispatched.
     *
     * @param input the pending APPROVAL continuation
     * @param outcome the committed approval outcome name, ignored for expiry
     * @param actor the committed decision actor, ignored for expiry
     * @param reason the committed decision explanation, ignored for expiry
     * @param waitOutcome the committed outcome passed by the fixed Process
     * @param effectId the stable approval-adoption Effect identity
     * @return the retained or newly reduced continuation
     */
    public DurableAgentContinuation approval(DurableAgentContinuation input, String outcome, String actor, String reason,
            WaitOutcome waitOutcome, String effectId) {
        requireRoute(input, Route.APPROVAL);
        Optional<DurableAgentContinuation> saved = result(input, effectId, "approval");
        DurableAgentFrame pending = frame(input);
        Optional<String> receipt = store.receipt(input.runId(), effectId, "approval", input.frameRef());
        ApprovalObservation observation;
        if (receipt.isPresent()) {
            observation = documents.read(receipt.orElseThrow(), ApprovalObservation.class);
        } else {
            if (saved.isPresent()) {
                throw new IllegalStateException("Cached approval result has no original Wait observation receipt");
            }
            DurableWaitObservation metadata = DurableWaitObservations.observe(waitOutcome, input.interaction().get("requestRef"), input.runId(), effectId, clock.instant());
            // Expiry carries no new business payload. Ignore values left by an earlier approval.
            DurableToolApprovalDecision decision = metadata.outcome() == WaitOutcome.TIMED_OUT
                    ? DurableToolApprovalDecision.expire("durable-timeout", "The approval opportunity expired")
                    : new DurableToolApprovalDecision(DurableToolApprovalDecision.Outcome.valueOf(outcome), actor,
                            reason);
            observation = new ApprovalObservation(decision, metadata);
            validateApprovalObservation(input, pending, observation);
            store.confirm(input.runId(), effectId, "approval", input.frameRef(), documents.save(observation));
            observation = documents.read(store.receipt(input.runId(), effectId, "approval", input.frameRef()).orElseThrow(), ApprovalObservation.class);
        }
        validateApprovalObservation(input, pending, observation);
        String originalObservationRef = store
            .receipt(input.runId(), effectId, "approval", input.frameRef())
            .orElseThrow(() -> new IllegalStateException("Original approval observation was not retained"));
        managed.adopted(input, pending, effectId, originalObservationRef, observation);
        if (saved.isPresent()) {
            return saved.orElseThrow();
        }
        var reducer = new DurableAgentProcessActions(deployments, store,
                Clock.fixed(observation.waitObservation().observedAt(), ZoneOffset.UTC), documents, managed);
        DurableToolApprovalDecision decision = observation.decision();
        return confirmResult(input, effectId, "approval",
                reducer.route(reducer.operations.applyToolApproval(pending, decision.outcome().name(), decision.actor(),
                        decision.reason(), observation.waitObservation().outcome())));
    }

    private static void validateApprovalObservation(DurableAgentContinuation input, DurableAgentFrame frame, ApprovalObservation observation) {
        DurableWaitObservations.requireRequest(observation.waitObservation(), input.interaction().get("requestRef"));
        if (!frame.agentRunId().equals(input.runId()) || !input.frameRef().equals(input.interaction().get("requestRef"))
                || !input.runId().equals(input.interaction().get("runId"))
                || !frame.toolApprovalRequest().get("approvalId").toString().equals(input.interaction().get("approvalId"))
                || !frame.toolApprovalRequest().get("deadline").toString().equals(input.interaction().get("deadline")))
            throw new IllegalArgumentException("Approval request identity or deadline changed");
        DurableWaitObservation metadata = observation.waitObservation();
        boolean expired = metadata.outcome() == WaitOutcome.TIMED_OUT;
        // A native timeout implies business expiry; an external expiry can also complete a Wait.
        if (expired && observation.decision().outcome() != DurableToolApprovalDecision.Outcome.EXPIRED) {
            throw new IllegalArgumentException("Approval observation contradicts the committed Wait deadline");
        }
    }

    /**
     * The original decision and first application observation, saved before business reduction.
     *
     * @param decision the original business approval decision, including expiry
     * @param waitObservation the prepared request identity, committed outcome and first application observation time
     */
    public record ApprovalObservation(DurableToolApprovalDecision decision, DurableWaitObservation waitObservation) {
        /**
         * Retains the original approval decision and prepared request and committed outcome.
         *
         * @param decision the non-null original business approval decision
         * @param waitObservation the non-null retained application observation
         */
        public ApprovalObservation {
            Objects.requireNonNull(decision, "decision");
            Objects.requireNonNull(waitObservation, "waitObservation");
        }
    }

    /**
     * Reads the effective deadline retained with the original approval interaction.
     *
     * @param input the APPROVAL continuation
     * @return the original approval deadline
     */
    public Instant approvalDeadline(DurableAgentContinuation input) {
        requireRoute(input, Route.APPROVAL);
        return Instant.parse(input.interaction().get("deadline"));
    }

    /**
     * Returns the process-variable value used to clear a prior approval payload.
     *
     * @return the empty string
     */
    public String clearApproval() {
        return "";
    }

    /**
     * Reads the effective deadline retained with the original question interaction.
     *
     * @param input the QUESTION continuation
     * @return the original question deadline
     */
    public Instant questionDeadline(DurableAgentContinuation input) {
        requireRoute(input, Route.QUESTION);
        return Instant.parse(input.interaction().get("deadline"));
    }

    /**
     * Reconstructs and verifies the exact frozen question for its Run and deadline.
     *
     * @param runId the owning Agent Run identity
     * @param requestRef the immutable question-evidence reference
     * @param deadline the original effective question deadline
     * @return the question matching the retained body, deadline and Run
     */
    public DurableQuestionRequest questionRequest(RunId runId, String requestRef, Instant deadline) {
        QuestionEvidence evidence = documents.read(requestRef, QuestionEvidence.class);
        DurableAgentFrame frame = documents.read(evidence.frameRef(), DurableAgentFrame.class);
        if (!frame.agentRunId().equals(runId.value())) {
            throw new IllegalArgumentException("Question evidence belongs to another Run");
        }
        DurableQuestionRequest request = operations.questionRequest(frame, deadline);
        if (!request.equals(evidence.request())) {
            throw new IllegalArgumentException("Question body or deadline does not match the frozen request");
        }
        return request;
    }

    /**
     * Immutable question evidence binds its body and effective deadline to the exact causal frame.
     *
     * @param frameRef the original causal-frame reference
     * @param request the frozen question body and effective deadline
     */
    public record QuestionEvidence(String frameRef, DurableQuestionRequest request) {
        /**
         * Retains the original causal-frame reference and frozen question.
         *
         * @param frameRef the non-null original frame reference
         * @param request the non-null frozen question
         */
        public QuestionEvidence {
            Objects.requireNonNull(frameRef, "frameRef");
            Objects.requireNonNull(request, "request");
        }
    }

    /**
     * Reads the approval request from the exact retained frame for the specified Run.
     *
     * @param runId the owning Agent Run identity
     * @param frameRef the immutable pending approval-frame reference
     * @param deadline the effective approval Wait deadline
     * @return the approval request derived from that exact frame
     */
    public DurableToolApprovalRequest approvalRequest(RunId runId, String frameRef, Instant deadline) {
        DurableAgentFrame frame = documents.read(frameRef, DurableAgentFrame.class);
        if (!frame.agentRunId().equals(runId.value())) {
            throw new IllegalArgumentException("Approval evidence belongs to another Run");
        }
        return operations.approvalRequest(frame, deadline);
    }

    /**
     * Reduces an already committed question answer or expiry, without executing a Tool.
     *
     * @param input the pending QUESTION continuation
     * @param answer the committed answer text, ignored for expiry
     * @param actor the committed answer actor, ignored for expiry
     * @param waitOutcome the committed outcome passed by the fixed Process
     * @param effectId the stable question-adoption Effect identity
     * @return the retained or newly reduced continuation
     */
    public DurableAgentContinuation question(DurableAgentContinuation input, String answer, String actor,
            WaitOutcome waitOutcome, String effectId) {
        requireRoute(input, Route.QUESTION);
        QuestionEvidence prepared = documents.read(input.interaction().get("requestRef"), QuestionEvidence.class);
        if (!input.frameRef().equals(prepared.frameRef()) || !input.runId().equals(input.interaction().get("runId")))
            throw new IllegalArgumentException("Question belongs to another prepared request");
        DurableQuestionRequest request = questionRequest(RunId.of(input.runId()), input.interaction().get("requestRef"), questionDeadline(input));
        if (!request.interactionId().equals(input.interaction().get("interactionId")))
            throw new IllegalArgumentException("Question interaction identity changed");
        Optional<DurableAgentContinuation> saved = result(input, effectId, "question");
        Optional<String> receipt = store.receipt(input.runId(), effectId, "question", input.frameRef());
        QuestionObservation observation;
        if (receipt.isPresent()) {
            observation = documents.read(receipt.orElseThrow(), QuestionObservation.class);
        } else {
            if (saved.isPresent()) throw new IllegalStateException("Cached question result has no original Wait observation receipt");
            DurableWaitObservation metadata = DurableWaitObservations.observe(waitOutcome, input.interaction().get("requestRef"), input.runId(), effectId, clock.instant());
            observation = new QuestionObservation(metadata.outcome() == WaitOutcome.TIMED_OUT
                    ? Optional.empty()
                    : Optional.of(new DurableQuestionAnswer(answer, actor)), metadata);
            validateQuestionObservation(input, observation);
            observation.answer().ifPresent(request::requireAnswer);
            store.confirm(input.runId(), effectId, "question", input.frameRef(), documents.save(observation));
            observation = documents.read(store.receipt(input.runId(), effectId, "question", input.frameRef()).orElseThrow(), QuestionObservation.class);
        }
        validateQuestionObservation(input, observation);
        observation.answer().ifPresent(request::requireAnswer);
        if (saved.isPresent()) return saved.orElseThrow();
        DurableAgentFrame pending = frame(input);
        var reducer = new DurableAgentProcessActions(deployments, store,
                Clock.fixed(observation.waitObservation().observedAt(), ZoneOffset.UTC), documents, managed);
        DurableAgentFrame answered = reducer.operations.applyQuestion(pending, observation.answer().orElse(null),
                observation.waitObservation().outcome() == WaitOutcome.TIMED_OUT, questionDeadline(input));
        return confirmResult(input, effectId, "question", reducer.route(reducer.operations.acceptTool(answered)));
    }

    private static void validateQuestionObservation(DurableAgentContinuation input, QuestionObservation observation) {
        DurableWaitObservation metadata = observation.waitObservation();
        boolean expired = metadata.outcome() == WaitOutcome.TIMED_OUT;
        DurableWaitObservations.requireRequest(metadata, input.interaction().get("requestRef"));
        if (expired == observation.answer().isPresent()) {
            throw new IllegalArgumentException("Question observation contradicts the committed Wait");
        }
    }

    /**
     * Original question outcome and application observation retained before business reduction.
     *
     * @param answer the committed answer, or empty for expiry
     * @param waitObservation the prepared request identity, committed outcome and first application observation time
     */
    public record QuestionObservation(Optional<DurableQuestionAnswer> answer, DurableWaitObservation waitObservation) {
        /**
         * Retains the optional answer and original Wait observation for validation on adoption.
         *
         * @param answer the non-null optional answer
         * @param waitObservation the non-null retained application observation
         */
        public QuestionObservation {
            answer = Objects.requireNonNull(answer, "answer");
            waitObservation = Objects.requireNonNull(waitObservation, "waitObservation");
        }
    }

    /**
     * Projects the terminal frame into the Session without changing the saved continuation.
     *
     * @param input the DONE continuation
     * @return the same continuation after Session projection
     */
    public DurableAgentContinuation finish(DurableAgentContinuation input) {
        requireRoute(input, Route.DONE);
        operations.projectSession(frame(input));
        return input;
    }

    /**
     * Idempotent Session projection before the next external boundary.
     *
     * @param input the continuation referencing the exact frame to project
     * @return the unchanged continuation after projection
     */
    public DurableAgentContinuation projectSession(DurableAgentContinuation input) {
        operations.projectSession(frame(input));
        return input;
    }

    /**
     * Reads the recovery policy frozen into this Effect occurrence.
     *
     * @param input the saved continuation
     * @return its original recovery plan
     */
    public EffectRecoveryPlan recovery(DurableAgentContinuation input) {
        return input.recoveryPlan();
    }

    /** Freezes positive and negative collect choices without invoking any Tool handler. @hidden */
    public PreparedCollect prepareChildCollect(DurableAgentContinuation input,String effectId){
        requireRoute(input,Route.TOOL);
        var retained=store.receipt(input.runId(),effectId,"child-collect-prepare",input.frameRef());
        CollectChoice choice;
        if(retained.isPresent())choice=documents.read(retained.orElseThrow(),CollectChoice.class);
        else {
            var frame=frame(input);var actual=collectEffect(input,effectId,frame.deadlineBound());
            choice=managed.childController().map(authority->authority.prepareCollect(input,frame,actual)).orElseGet(()->new CollectChoice(null));
            Objects.requireNonNull(choice,"collect choice");validateCollect(input,effectId,choice.prepared());
            store.confirm(input.runId(),effectId,"child-collect-prepare",input.frameRef(),documents.save(choice));
            choice=documents.read(store.receipt(input.runId(),effectId,"child-collect-prepare",input.frameRef()).orElseThrow(),CollectChoice.class);
        }
        validateCollect(input,effectId,choice.prepared());return choice.prepared();
    }
    public Instant childCollectDeadline(PreparedCollect prepared){return Objects.requireNonNull(prepared).deadline();}
    public CollectWake clearChildCollectWake(){return null;}
    /** Accepts the original native Wait, then retains/selects the original Tool observation under its original occurrence. @hidden */
    public DurableAgentContinuation acceptChildCollect(DurableAgentContinuation input,PreparedCollect prepared,
            CollectWake wake,WaitOutcome waitOutcome,String effectId){
        requireRoute(input,Route.TOOL);Objects.requireNonNull(prepared);validateCollect(input,prepared.toolEffectId(),prepared);
        var originalChoice=store.receipt(input.runId(),prepared.toolEffectId(),"child-collect-prepare",input.frameRef())
                .map(ref->documents.read(ref,CollectChoice.class)).orElseThrow(()->new IllegalStateException("Original collect preparation receipt missing"));
        if(!prepared.equals(originalChoice.prepared()))throw new IllegalStateException("Different original collect choice");
        var winner=result(input,prepared.toolEffectId(),"tool");if(winner.isPresent())return winner.orElseThrow();
        var retained=store.receipt(input.runId(),effectId,"child-collect-accept",input.frameRef());
        CollectObservation observation;
        if(retained.isPresent())observation=documents.read(retained.orElseThrow(),CollectObservation.class);
        else {
            var raw=store.receipt(input.runId(),effectId,"child-collect-observation",input.frameRef());
            if(raw.isEmpty()) {
                var first=DurableWaitObservations.observe(waitOutcome, prepared.toolEffectId(), input.runId(), effectId, clock.instant());
                CollectWake original=first.outcome()==WaitOutcome.TIMED_OUT?null:Objects.requireNonNull(wake,"collect wake");
                validateCollectWake(input,prepared,first,original);
                store.confirm(input.runId(),effectId,"child-collect-observation",input.frameRef(),documents.save(new CollectWaitObservation(first,original)));
                raw=store.receipt(input.runId(),effectId,"child-collect-observation",input.frameRef());
            }
            CollectWaitObservation retainedWait=documents.read(raw.orElseThrow(),CollectWaitObservation.class);
            DurableWaitObservation metadata=retainedWait.waitObservation();
            CollectWake accepted=retainedWait.wake();
            validateCollectWake(input,prepared,metadata,accepted);
            var observed=Objects.requireNonNull(managed.childController().orElseThrow().acceptCollect(prepared,metadata,accepted,
                    collectEffect(input,effectId,prepared.deadline())),"collect observation");
            observation=new CollectObservation(prepared,metadata,AgentObservationCodec.encodeToolResult(observed.result()),observed.deliveryCutRef(),observed.observedAt());
            store.confirm(input.runId(),effectId,"child-collect-accept",input.frameRef(),documents.save(observation));
            observation=documents.read(store.receipt(input.runId(),effectId,"child-collect-accept",input.frameRef()).orElseThrow(),CollectObservation.class);
        }
        if(!observation.prepared().equals(prepared))throw new IllegalStateException("Collect observation changed original preparation");
        validateCollectRequest(input.runId(),prepared,observation.waitObservation());
        var originalTool=store.receipt(input.runId(),prepared.toolEffectId(),"tool",input.frameRef());
        if(originalTool.isEmpty()){
            AgentObservationCodec.decodeToolResult(observation.result());
            var toolObservation=new Observation(frame(input).withToolResult(observation.result()),observation.observedAt());
            store.confirm(input.runId(),prepared.toolEffectId(),"tool",input.frameRef(),documents.save(toolObservation));
            originalTool=store.receipt(input.runId(),prepared.toolEffectId(),"tool",input.frameRef());
        }
        return confirmResult(input,prepared.toolEffectId(),"tool",reduceObservation(readReceipt(input,prepared.toolEffectId(),"tool",originalTool.orElseThrow()),
                (reducer,frame)->reducer.route(reducer.operations.acceptTool(frame))));
    }
    private static void validateCollectWake(DurableAgentContinuation input,PreparedCollect prepared,
            DurableWaitObservation observation,CollectWake wake) {
        validateCollectRequest(input.runId(),prepared,observation);
        if((observation.outcome()==WaitOutcome.COMPLETED)!=(wake!=null))
            throw new IllegalArgumentException("Child collect outcome contradicts original wake");
        if(wake!=null&&(!input.runId().equals(wake.runId())||!input.frameRef().equals(wake.inputFrameRef())
                ||!prepared.toolEffectId().equals(wake.toolEffectId())||!prepared.requestRef().equals(wake.requestRef())))
            throw new IllegalArgumentException("Child collect wake belongs to another original occurrence");
    }
    public record CollectWaitObservation(DurableWaitObservation waitObservation,CollectWake wake) {
        public CollectWaitObservation { Objects.requireNonNull(waitObservation,"waitObservation"); }
    }
    private static void validateCollectRequest(String runId,PreparedCollect prepared,DurableWaitObservation metadata){
        if(!runId.equals(prepared.runId()) || !prepared.toolEffectId().equals(metadata.requestId()))
            throw new IllegalArgumentException("Child collect observation belongs to another prepared request");
    }
    public record CollectObservation(PreparedCollect prepared,DurableWaitObservation waitObservation,Map<String,Object> result,String deliveryCutRef,Instant observedAt){
        public CollectObservation {Objects.requireNonNull(prepared);Objects.requireNonNull(waitObservation);result=Map.copyOf(result);AgentObservationCodec.decodeToolResult(result);
            deliveryCutRef=io.github.ohyusu.longo.durable.evidence.EvidenceDigests.require(deliveryCutRef);Objects.requireNonNull(observedAt);}
    }
    private void validateCollect(DurableAgentContinuation input,String effectId,PreparedCollect prepared){
        if(prepared!=null&&(!prepared.runId().equals(input.runId())||!prepared.inputFrameRef().equals(input.frameRef())
                ||!prepared.toolEffectId().equals(effectId)||prepared.deadline().isAfter(frame(input).deadlineBound())))
            throw new IllegalArgumentException("Collect preparation changed original identity or deadline");
    }
    private static DurableEffectContext collectEffect(DurableAgentContinuation input,String effectId,Instant deadline){
        var actual=DurableEffectContext.capture(effectId,deadline,Optional.empty());
        if(!actual.invocationAuthority().orElseThrow(()->new IllegalStateException("Collect requires original native Effect")).runId().equals(input.runId()))
            throw new IllegalStateException("Collect has another native Run authority");
        return actual;
    }

    private DurableAgentContinuation execute(DurableAgentContinuation input, String effectId, Route expected,
            String operation, Function<DurableAgentFrame, DurableAgentFrame> dispatch,
            BiFunction<DurableAgentProcessActions, DurableAgentFrame, DurableAgentContinuation> reduce) {
        requireRoute(input, expected);
        Optional<DurableAgentContinuation> saved = result(input, effectId, operation);
        if (saved.isPresent()) {
            return saved.orElseThrow();
        }
        Optional<String> receipt = store.receipt(input.runId(), effectId, operation, input.frameRef());
        if (receipt.isPresent()) {
            return confirmResult(input, effectId, operation,
                    reduceObservation(readReceipt(input, effectId, operation, receipt.orElseThrow()), reduce));
        }
        DurableAgentFrame frame = frame(input);
        if (expected == Route.PROVIDER) {
            Optional<Observation> accepted = operations.acceptedProviderOutcome(frame, effectId);
            if (accepted.isPresent()) {
                Observation observation = accepted.orElseThrow();
                store.confirm(input.runId(), effectId, operation, input.frameRef(), documents.save(observation));
                return confirmResult(input, effectId, operation, reduceObservation(observation, reduce));
            }
        }
        if (frame.deadlineExpired(clock.instant())) {
            // No receipt is not proof that an earlier dispatch did not execute.
            throw new IllegalStateException("Execution deadline expired without a confirmed Effect receipt");
        }
        DurableAgentFrame observed = dispatch.apply(frame);
        Observation observation = confirm(input, effectId, operation, observed);
        return confirmResult(input, effectId, operation, reduceObservation(observation, reduce));
    }

    private EffectReconcileOutcome<DurableAgentContinuation> reconcile(DurableAgentContinuation input, String effectId,
            Route expected, String operation,
            BiFunction<DurableAgentProcessActions, DurableAgentFrame, DurableAgentContinuation> reduce,
            Supplier<EffectReconcileOutcome<DurableAgentFrame>> external) {
        requireRoute(input, expected);
        Optional<DurableAgentContinuation> saved = result(input, effectId, operation);
        if (saved.isPresent()) {
            return new EffectReconcileOutcome.ConfirmedResult<>(saved.orElseThrow());
        }
        Optional<String> receipt = store.receipt(input.runId(), effectId, operation, input.frameRef());
        if (receipt.isPresent()) {
            return new EffectReconcileOutcome.ConfirmedResult<>(
                    confirmResult(input, effectId, operation,
                            reduceObservation(readReceipt(input, effectId, operation, receipt.orElseThrow()), reduce)));
        }
        EffectReconcileOutcome<DurableAgentFrame> outcome = external.get();
        if (outcome instanceof EffectReconcileOutcome.ConfirmedResult<DurableAgentFrame> confirmed) {
            Observation observation = confirm(input, effectId, operation, confirmed.value());
            return new EffectReconcileOutcome.ConfirmedResult<>(
                    confirmResult(input, effectId, operation, reduceObservation(observation, reduce)));
        }
        if (outcome instanceof EffectReconcileOutcome.ConfirmedNotExecuted<?>) {
            DurableAgentFrame frame = frame(input);
            if (frame.deadlineExpired(clock.instant())) {
                Observation observation =
                        confirm(input, effectId, operation, operations.expireConfirmedNotExecuted(frame));
                return new EffectReconcileOutcome.ConfirmedResult<>(
                        confirmResult(input, effectId, operation, reduceObservation(observation, reduce)));
            }
            return new EffectReconcileOutcome.ConfirmedNotExecuted<>();
        }
        return new EffectReconcileOutcome.StillUnknown<>();
    }

    private Observation confirm(DurableAgentContinuation input, String effectId, String operation,
            DurableAgentFrame observed) {
        if (!input.runId().equals(observed.agentRunId())) {
            throw new IllegalStateException("Effect returned a different Run identity");
        }
        String runtimeRef = operation.equals("materialize")
                ? managed
            .captureMaterialization(input, effectId, observed,
                    DurableEffectContext.capture(effectId,
                            observed.deadlineBound(), Optional.empty()))
            .orElse(null)
                : null;
        Observation observation = new Observation(observed, clock.instant(), runtimeRef);
        store.confirm(input.runId(), effectId, operation, input.frameRef(), documents.save(observation));
        if (operation.equals("materialize")) {
            // confirm may race another invocation. Reduce only the immutable receipt's actual winner.
            String winner = store.receipt(input.runId(), effectId, operation, input.frameRef()).orElseThrow();
            return readReceipt(input, effectId, operation, winner);
        }
        return observation;
    }

    private Optional<DurableAgentContinuation> result(DurableAgentContinuation input, String effectId, String operation) {
        return store
            .receipt(input.runId(), effectId, operation + ":result", input.frameRef())
            .map(digest -> {
                DurableAgentContinuation saved = documents.read(digest, DurableAgentContinuation.class);
                if (!saved.runId().equals(input.runId())) {
                    throw new IllegalStateException("Effect result belongs to a different Run");
                }
                frame(saved);
                managed.verifyResult(input,effectId,operation,digest);
                if (operation.equals("materialize")) {
                    String original = store
                        .receipt(input.runId(), effectId, operation, input.frameRef())
                        .orElseThrow(() -> new IllegalStateException("Cached materialization has no original receipt"));
                    readReceipt(input, effectId, operation, original);
                }
                return saved;
            });
    }

    private DurableAgentContinuation confirmResult(DurableAgentContinuation input, String effectId, String operation,
            DurableAgentContinuation result) {
        String allowRef=documents.save(result);
        if(managed.resultSelectionEnabled(frame(input))) {
            String original=store.receipt(input.runId(),effectId,operation,input.frameRef())
                    .orElseThrow(()->new IllegalStateException("Selection requires original observation"));
            DurableAgentFrame observed;
            if(operation.equals("approval")) {
                observed=frame(input);
            } else if(operation.equals("question")) {
                var question=documents.read(original,QuestionObservation.class);
                validateQuestionObservation(input,question);
                var reducer=new DurableAgentActionBridge(deployments,Clock.fixed(question.waitObservation().observedAt(),ZoneOffset.UTC),managed);
                observed=reducer.applyQuestion(frame(input),question.answer().orElse(null),
                        question.waitObservation().outcome()==WaitOutcome.TIMED_OUT,questionDeadline(input));
            } else {
                observed=readReceipt(input,effectId,operation,original).frame();
            }
            Map<String,String> stops=new LinkedHashMap<>();
            for(String reason:DurableAgentManagedRuntime.ExecutionRefused.reasonCodes()) {
                var stopped=operations.stopAdoption(observed,reason);
                stops.put(reason,documents.save(checkpoint(stopped,Route.DONE,RECEIPT_RECOVERY)));
            }
            String selected=managed.selectResult(new DurableAgentManagedRuntime.ResultSelection(input,effectId,operation,
                    original,observed,allowRef,stops,successfulFrame(result))).orElseThrow(()->new IllegalStateException("Managed result selection was not recorded"));
            var winner=documents.read(selected,DurableAgentContinuation.class);
            if(!winner.runId().equals(input.runId()))throw new IllegalStateException("Selected result belongs to another Run");
            frame(winner);managed.verifyResult(input,effectId,operation,selected);return winner;
        }
        store.confirm(input.runId(), effectId, operation + ":result", input.frameRef(), allowRef);
        return result;
    }

    private String successfulFrame(DurableAgentContinuation candidate){
        DurableAgentFrame value=frame(candidate);
        return value.done()&&value.outcome().termination()==io.github.ohyusu.longo.api.runtime.RunTermination.COMPLETED
                ?candidate.frameRef():null;
    }

    private Observation readReceipt(DurableAgentContinuation input, String effectId, String operation, String digest) {
        Observation result = documents.read(digest, Observation.class);
        if (!result.frame().agentRunId().equals(input.runId())) {
            throw new IllegalStateException("Effect receipt belongs to a different Run");
        }
        if (operation.equals("materialize")) {
            managed.verifyMaterialization(input, effectId, "sha256:" + digest, result);
        }
        return result;
    }

    private DurableAgentContinuation reduceObservation(Observation observed,
            BiFunction<DurableAgentProcessActions, DurableAgentFrame, DurableAgentContinuation> reduce) {
        var reducer = new DurableAgentProcessActions(deployments, store,
                Clock.fixed(observed.observedAt(), ZoneOffset.UTC), documents, managed);
        return reduce.apply(reducer, observed.frame());
    }

    /**
     * Confirmed observation time is part of the immutable business evidence.
     *
     * @param frame the original observed Agent frame
     * @param observedAt the original observation time used during deterministic reduction
     * @param materializationRuntimeRef the managed materialization evidence reference, or {@code null} when absent
     */
    public record Observation(DurableAgentFrame frame, Instant observedAt,
            @JsonInclude(JsonInclude.Include.NON_NULL) String materializationRuntimeRef) {
        /**
         * Retains an observation without managed materialization evidence.
         *
         * @param frame the original observed Agent frame
         * @param observedAt the original observation time
         */
        public Observation(DurableAgentFrame frame, Instant observedAt) {
            this(frame, observedAt, null);
        }

        /**
         * Retains the original frame, time and optional managed materialization reference.
         *
         * @param frame the non-null original observed Agent frame
         * @param observedAt the non-null original observation time
         * @param materializationRuntimeRef the materialization digest reference, or {@code null} when absent
         */
        public Observation {
            Objects.requireNonNull(frame, "frame");
            Objects.requireNonNull(observedAt, "observedAt");
            if (materializationRuntimeRef != null) {
                materializationRuntimeRef = WireScalars.digest(materializationRuntimeRef,
                        "materializationRuntimeRef");
            }
        }
    }

    private DurableAgentContinuation afterMaterialization(DurableAgentFrame frame) {
        if (frame.done()) {
            return checkpoint(frame, Route.DONE, RECEIPT_RECOVERY);
        }
        frame = operations.admitStep(frame);
        if (frame.done()) {
            return checkpoint(frame, Route.DONE, RECEIPT_RECOVERY);
        }
        return checkpoint(frame, Route.PROVIDER, recoverable(operations.providerRecoveryPlan(frame)));
    }

    private DurableAgentContinuation route(DurableAgentFrame frame) {
        if (frame.done()) {
            return checkpoint(frame, Route.DONE, RECEIPT_RECOVERY);
        }
        if (!frame.finalizationCandidate().isEmpty()) {
            return checkpoint(frame, Route.FINALIZATION, RECEIPT_RECOVERY);
        }
        if (frame.currentStep().isEmpty()) {
            return checkpoint(frame, Route.STEP, RECEIPT_RECOVERY);
        }
        if (!frame.toolApprovalRequest().isEmpty()) {
            return checkpoint(frame, Route.APPROVAL, RECEIPT_RECOVERY);
        }
        if (!frame.toolBatchAdmitted()) {
            if (frame.toolAdmissionIndex() == 0) {
                frame = operations.prepareToolBatch(frame);
            }
            if (frame.done()) {
                return checkpoint(frame, Route.DONE, RECEIPT_RECOVERY);
            }
            if (!frame.toolBatchAdmitted()) {
                return checkpoint(frame, Route.ADMISSION, RECEIPT_RECOVERY);
            }
        }
        while (frame.hasMoreTools()) {
            frame = operations.prepareTool(frame);
            if (frame.currentToolResult().isEmpty()) {
                if (!operations.isQuestion(frame)) {
                    return checkpoint(frame, Route.TOOL, recoverable(operations.recoveryPlan(frame)));
                }
                Optional<DurableQuestionRequest> preparedQuestion;
                try {
                    Instant deadline = operations.questionDeadline(frame);
                    preparedQuestion = Optional.of(operations.questionRequest(frame, deadline));
                } catch (IllegalArgumentException invalid) {
                    preparedQuestion = Optional.empty();
                    frame = frame.withToolResult(AgentObservationCodec.encodeToolResult(ToolResult.failure("question."
                            + "invalid-input", "Question input was invalid")));
                }
                if (preparedQuestion.isPresent()) {
                    DurableQuestionRequest question = preparedQuestion.orElseThrow();
                    if (frame.interactionCreatedCount() == DurableAgentInteractions.LIMIT) {
                        return checkpoint(operations.interactionLimit(frame), Route.DONE, RECEIPT_RECOVERY);
                    }
                    frame = frame.reserveInteraction();
                    String reference = documents.save(frame);
                    String requestReference = documents.save(new QuestionEvidence(reference, question));
                    return new DurableAgentContinuation(frame.agentRunId(), reference, Route.QUESTION, RECEIPT_RECOVERY,
                            Map.of("requestRef", requestReference, "interactionId", question.interactionId(), "runId",
                                    frame.agentRunId(), "deadline", question.deadline().toString(), "interactionOrdinal",
                                    Integer.toString(frame.interactionCreatedCount())));
                }
            }
            frame = operations.acceptTool(frame);
            if (frame.done()) {
                return checkpoint(frame, Route.DONE, RECEIPT_RECOVERY);
            }
        }
        return checkpoint(operations.completeToolBatch(frame), Route.STEP, RECEIPT_RECOVERY);
    }

    private DurableAgentContinuation checkpoint(DurableAgentFrame frame, Route route, EffectRecoveryPlan plan) {
        String reference = documents.save(frame);
        Map<String, String> interaction = Map.of();
        if (route == Route.APPROVAL) {
            var summary = new LinkedHashMap<String, String>();
            summary.put("requestRef", reference);
            summary.put("approvalId", frame.toolApprovalRequest().get("approvalId").toString());
            summary.put("runId", frame.agentRunId());
            summary.put("deadline", frame.toolApprovalRequest().get("deadline").toString());
            summary.put("interactionOrdinal", Integer.toString(frame.interactionCreatedCount()));
            var call = AgentObservationCodec.decodeToolCall(AgentObservationCodec.map(frame
                        .toolApprovalRequest()
                        .get("toolCall"), "toolCall"));
            frame
                .preparedCall(call.id().value())
                .ifPresent(ref -> summary.put("preparedCallRef", ref));
            interaction = Map.copyOf(summary);
        }
        return new DurableAgentContinuation(frame.agentRunId(), reference, route, plan, interaction);
    }

    private static EffectRecoveryPlan recoverable(EffectRecoveryPlan plan) {
        return plan.mode() == EffectRecoveryPlan.Mode.MANUAL ? RECEIPT_RECOVERY : plan;
    }

    private static void requireRoute(DurableAgentContinuation input, Route expected) {
        if (!Objects.requireNonNull(input, "input").route().equals(expected.name())) {
            throw new IllegalArgumentException("Unexpected Agent continuation route");
        }
    }
}
