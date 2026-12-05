package io.github.ohyusu.longo.durable.child;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.util.UUID;
import io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.*;
import io.github.ohyusu.longo.durable.child.DurableChildFrame.Route;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservations;
import io.github.ohyusu.longo.durable.effect.DurableWaitObservation;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** Original native Effects and receipts for a single bounded Child controller. @hidden */
public final class DurableChildProcessActions {
    public static final String BEAN_NAME = "compileflowDurableChildActions";
    private static final String LOAD = "child-load";
    private static final String EXECUTE = "child-work";
    private static final String RECORD = "child-record";
    private static final String WAKE = "child-wake";
    private final DurableChildControllerAuthority authority;
    private final DurableEvidenceStore store;
    private final EvidenceDocuments documents;
    private final Clock clock;

    public DurableChildProcessActions(DurableChildControllerAuthority authority, DurableEvidenceStore store,
            Clock clock) {
        this.authority = Objects.requireNonNull(authority, "authority");
        this.store = Objects.requireNonNull(store, "store");
        this.documents = new EvidenceDocuments(store);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public DurableChildContinuation initial(Origin origin) { return checkpoint(DurableChildFrame.loading(origin)); }
    public boolean unowned() { return false; }
    public boolean foregroundOwner() { return true; }
    public Wake clearWake() { return null; }

    public DurableChildFrame frame(DurableChildContinuation input) {
        DurableChildFrame frame = documents.read(input.frameRef(), DurableChildFrame.class);
        if (!frame.origin().runId().equals(input.runId()) || !frame.route().name().equals(input.route())
                || !Objects.equals(frame.waitRequestId(), input.waitRequestId()))
            throw new IllegalStateException("Child checkpoint identity mismatch");
        return frame;
    }

    public Instant waitDeadline(DurableChildContinuation input) {
        return require(input, Route.WAIT).origin().deadline();
    }

    public DurableChildContinuation load(DurableChildContinuation input, String effectId) {
        DurableChildFrame frame = require(input, Route.LOAD);
        var selected = result(input, effectId, LOAD);
        if (selected.isPresent()) return selected.orElseThrow();
        var retained = store.receipt(input.runId(), effectId, LOAD, input.frameRef());
        Selection choice;
        if (retained.isPresent()) {
            choice = documents.read(retained.orElseThrow(), Selection.class);
        } else {
            choice = authority.load(frame.origin(), input.frameRef(), nativeEffect(frame.origin(), effectId));
            Objects.requireNonNull(choice, "selection");
            store.confirm(input.runId(), effectId, LOAD, input.frameRef(), documents.save(choice));
            choice = documents.read(store.receipt(input.runId(), effectId, LOAD, input.frameRef()).orElseThrow(), Selection.class);
        }
        Objects.requireNonNull(choice, "selection");
        Route route = switch (choice.kind()) { case WORK -> Route.EXECUTE; case WAIT -> Route.WAIT; case CLOSED -> Route.CLOSED; };
        return confirm(input, effectId, LOAD, new DurableChildFrame(1, frame.origin(), route,
                choice.work(), null, null, choice.closureRef(), route == Route.WAIT ? effectId : null));
    }

    public DurableChildContinuation dispatch(DurableChildContinuation input, String effectId) {
        DurableChildFrame frame = require(input, Route.EXECUTE);
        var selected = result(input, effectId, EXECUTE);
        if (selected.isPresent()) return selected.orElseThrow();
        var retained = store.receipt(input.runId(), effectId, EXECUTE, input.frameRef());
        if (retained.isPresent()) return reduceWork(input, effectId, retained.orElseThrow());
        DurableEffectContext captured = nativeEffect(frame.origin(), effectId);
        DurableEffectContext effect = new DurableEffectContext(effectId, workDeadline(frame),
                captured.invocationAuthority(), Optional.empty());
        // Only the original authority can distinguish a first not-started expiry from a lost transaction receipt.
        // A later clock alone never turns a previously dispatched UNKNOWN into EXPIRED.
        Observation observation = Objects.requireNonNull(authority.dispatch(frame.origin(), frame.work(), effect),
                "observation");
        String observationRef = documents.save(new WorkObservation(1, frame.origin(), frame.work(), input.frameRef(),
                effectId, observation));
        store.confirm(input.runId(), effectId, EXECUTE, input.frameRef(), observationRef);
        return reduceWork(input, effectId, observationRef);
    }

    /** Missing receipts remain unknown; this action never invents proof of non-execution. */
    public EffectReconcileOutcome<DurableChildContinuation> reconcileDispatch(DurableChildContinuation input,
            String effectId) {
        require(input, Route.EXECUTE);
        var selected = result(input, effectId, EXECUTE);
        if (selected.isPresent()) return new EffectReconcileOutcome.ConfirmedResult<>(selected.orElseThrow());
        var retained = store.receipt(input.runId(), effectId, EXECUTE, input.frameRef());
        if (retained.isPresent())
            return new EffectReconcileOutcome.ConfirmedResult<>(reduceWork(input, effectId, retained.orElseThrow()));
        DurableChildFrame frame=require(input,Route.EXECUTE);
        var effect=DurableEffectContext.capture(effectId,workDeadline(frame),Optional.empty());
        var recovered=authority.recover(frame.origin(),frame.work(),effect);
        if(recovered.isPresent()){
            String observationRef=documents.save(new WorkObservation(1,frame.origin(),frame.work(),input.frameRef(),effectId,recovered.orElseThrow()));
            store.confirm(input.runId(),effectId,EXECUTE,input.frameRef(),observationRef);
            return new EffectReconcileOutcome.ConfirmedResult<>(reduceWork(input,effectId,observationRef));
        }
        return new EffectReconcileOutcome.StillUnknown<>();
    }

    public EffectRecoveryPlan recovery(DurableChildContinuation input) {
        require(input, Route.EXECUTE);
        return EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(100), Duration.ofSeconds(30));
    }

    public DurableChildContinuation recordResult(DurableChildContinuation input, String effectId) {
        DurableChildFrame frame = require(input, Route.RECORD);
        var selected = result(input, effectId, RECORD);
        if (selected.isPresent()) return selected.orElseThrow();
        WorkObservation observation = documents.read(frame.observationRef(), WorkObservation.class);
        validateWork(frame, frame.workEffectId(), observation);
        if (!store.receipt(input.runId(), frame.workEffectId(), EXECUTE, observation.controllerFrameRef())
                .filter(frame.observationRef()::equals).isPresent())
            throw new IllegalStateException("Child record has no original work receipt");
        authority.record(frame.origin(), frame.work(), frame.workEffectId(), frame.observationRef(),
                nativeEffect(frame.origin(), effectId));
        return confirm(input, effectId, RECORD, DurableChildFrame.loading(frame.origin()));
    }

    public DurableChildContinuation wake(DurableChildContinuation input, Wake wake,
            WaitOutcome waitOutcome, String effectId) {
        DurableChildFrame frame = require(input, Route.WAIT);
        var selected = result(input, effectId, WAKE);
        if (selected.isPresent()) return selected.orElseThrow();
        var retained = store.receipt(input.runId(), effectId, WAKE, input.frameRef());
        if (retained.isEmpty()) {
            DurableWaitObservation first = DurableWaitObservations.observe(waitOutcome, frame.waitRequestId(),
                    input.runId(), effectId, clock.instant());
            Wake original = first.outcome() == WaitOutcome.TIMED_OUT ? null : Objects.requireNonNull(wake, "wake");
            validateWake(input, first, original);
            store.confirm(input.runId(), effectId, WAKE, input.frameRef(), documents.save(new WakeObservation(first, original)));
            retained = store.receipt(input.runId(), effectId, WAKE, input.frameRef());
        }
        WakeObservation observation = documents.read(retained.orElseThrow(), WakeObservation.class);
        validateWake(input, observation.waitObservation(), observation.wake());
        authority.wakeAccepted(frame.origin(), observation.waitObservation(), observation.wake(), nativeEffect(frame.origin(), effectId));
        return confirm(input, effectId, WAKE, DurableChildFrame.loading(frame.origin()));
    }

    private static void validateWake(DurableChildContinuation input, DurableWaitObservation observation, Wake wake) {
        DurableWaitObservations.requireRequest(observation, input.waitRequestId());
        if ((observation.outcome() == WaitOutcome.COMPLETED) != (wake != null))
            throw new IllegalArgumentException("Wait outcome contradicts its retained wake");
        if (wake != null && (!input.runId().equals(wake.runId())
                || !input.frameRef().equals(wake.controllerFrameRef())
                || !input.waitRequestId().equals(wake.waitRequestId())))
            throw new IllegalArgumentException("Wake belongs to another Run or prepared Wait request");
    }

    public record WakeObservation(DurableWaitObservation waitObservation, Wake wake) {
        public WakeObservation { Objects.requireNonNull(waitObservation, "waitObservation"); }
    }

    private DurableChildContinuation reduceWork(DurableChildContinuation input, String effectId, String ref) {
        DurableChildFrame frame = require(input, Route.EXECUTE);
        WorkObservation observation = documents.read(ref, WorkObservation.class);
        if (!input.frameRef().equals(observation.controllerFrameRef()))
            throw new IllegalStateException("Child observation has another controller input");
        validateWork(frame, effectId, observation);
        return confirm(input, effectId, EXECUTE, new DurableChildFrame(1, frame.origin(), Route.RECORD,
                frame.work(), effectId, ref, null, null));
    }

    private static void validateWork(DurableChildFrame frame, String workEffectId, WorkObservation observed) {
        if (!frame.origin().equals(observed.origin()) || !frame.work().equals(observed.work())
                || !workEffectId.equals(observed.workEffectId()))
            throw new IllegalStateException("Child observation belongs to another original invocation");
    }

    private static Instant workDeadline(DurableChildFrame frame) {
        // The original business deadline keeps its precision and identity. Only this
        // invocation is intersected with the native controller's admitted time bound.
        return frame.work().deadline().isBefore(frame.origin().deadline())
                ? frame.work().deadline() : frame.origin().deadline();
    }

    private DurableEffectContext nativeEffect(Origin origin, String effectId) {
        DurableEffectContext child = DurableEffectContext.capture(effectId, origin.deadline(), Optional.empty());
        var invocation = child.invocationAuthority().orElseThrow(
                () -> new IllegalStateException("Child action requires its original native Effect invocation"));
        if (!origin.runId().equals(invocation.runId()))
            throw new IllegalStateException("Child action has another native Run authority");
        return child;
    }

    private DurableChildFrame require(DurableChildContinuation input, Route expected) {
        DurableChildFrame frame = frame(Objects.requireNonNull(input, "input"));
        if (frame.route() != expected) throw new IllegalArgumentException("Unexpected Child route");
        return frame;
    }

    private Optional<DurableChildContinuation> result(DurableChildContinuation input, String effectId, String op) {
        return store.receipt(input.runId(), effectId, op + ":result", input.frameRef())
                .map(ref -> documents.read(ref, DurableChildContinuation.class)).map(value -> {
                    if (!input.runId().equals(value.runId()) || !frame(input).origin().equals(frame(value).origin()))
                        throw new IllegalStateException("Child result changed original identity");
                    return value;
                });
    }

    private DurableChildContinuation confirm(DurableChildContinuation input, String effectId, String op,
            DurableChildFrame next) {
        DurableChildContinuation result = checkpoint(next);
        store.confirm(input.runId(), effectId, op + ":result", input.frameRef(), documents.save(result));
        return result(input, effectId, op).orElseThrow();
    }

    private DurableChildContinuation checkpoint(DurableChildFrame frame) {
        return new DurableChildContinuation(frame.origin().runId(), documents.save(frame), frame.route().name(), frame.waitRequestId());
    }

    /** Receipt identity binds both the original source occurrence and its immutable result. */
    public record WorkObservation(int schemaVersion, Origin origin, Work work, String controllerFrameRef, String workEffectId,
            Observation observation) {
        public WorkObservation {
            if (schemaVersion != 1) throw new IllegalArgumentException("Unknown Child observation schema");
            Objects.requireNonNull(origin, "origin");
            Objects.requireNonNull(work, "work");
            controllerFrameRef = EvidenceDigests.require(controllerFrameRef);
            UUID.fromString(Objects.requireNonNull(workEffectId, "workEffectId"));
            Objects.requireNonNull(observation, "observation");
        }
    }
}
