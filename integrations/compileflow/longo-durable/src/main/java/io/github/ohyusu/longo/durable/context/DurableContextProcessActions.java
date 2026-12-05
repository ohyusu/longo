package io.github.ohyusu.longo.durable.context;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.util.UUID;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority.*;
import io.github.ohyusu.longo.durable.context.DurableContextFrame.Route;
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

/** Original native Effects and receipts for a single bounded Context controller. @hidden */
public final class DurableContextProcessActions {
    public static final String BEAN_NAME = "compileflowDurableContextActions";
    private static final String LOAD = "context-load";
    private static final String READ = "context-read";
    private static final String RECORD = "context-record";
    private static final String WAKE = "context-wake";
    private final DurableContextControllerAuthority authority;
    private final DurableEvidenceStore store;
    private final EvidenceDocuments documents;
    private final Clock clock;

    public DurableContextProcessActions(DurableContextControllerAuthority authority, DurableEvidenceStore store,
            Clock clock) {
        this.authority = Objects.requireNonNull(authority, "authority");
        this.store = Objects.requireNonNull(store, "store");
        this.documents = new EvidenceDocuments(store);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public DurableContextContinuation initial(Origin origin) { return checkpoint(DurableContextFrame.loading(origin)); }
    public Wake clearWake() { return null; }

    public DurableContextFrame frame(DurableContextContinuation input) {
        DurableContextFrame frame = documents.read(input.frameRef(), DurableContextFrame.class);
        if (!frame.origin().runId().equals(input.runId()) || !frame.route().name().equals(input.route())
                || !Objects.equals(frame.waitRequestId(), input.waitRequestId()))
            throw new IllegalStateException("Context checkpoint identity mismatch");
        return frame;
    }

    public Instant waitDeadline(DurableContextContinuation input) {
        return require(input, Route.WAIT).origin().deadline();
    }

    public DurableContextContinuation load(DurableContextContinuation input, String effectId) {
        DurableContextFrame frame = require(input, Route.LOAD);
        var selected = result(input, effectId, LOAD);
        if (selected.isPresent()) return selected.orElseThrow();
        var retained = store.receipt(input.runId(), effectId, LOAD, input.frameRef());
        Selection choice;
        if (retained.isPresent()) {
            choice = documents.read(retained.orElseThrow(), Selection.class);
        } else {
            choice = authority.load(frame.origin(), input.frameRef(), nativeEffect(frame.origin(), effectId));
            validateChoice(frame.origin(), choice);
            store.confirm(input.runId(), effectId, LOAD, input.frameRef(), documents.save(choice));
            choice = documents.read(store.receipt(input.runId(), effectId, LOAD, input.frameRef()).orElseThrow(), Selection.class);
        }
        validateChoice(frame.origin(), choice);
        Route route = switch (choice.kind()) { case WORK -> Route.READ; case WAIT -> Route.WAIT; case CLOSED -> Route.CLOSED; };
        return confirm(input, effectId, LOAD, new DurableContextFrame(1, frame.origin(), route,
                choice.work(), null, null, choice.closureRef(), route == Route.WAIT ? effectId : null));
    }

    public DurableContextContinuation dispatch(DurableContextContinuation input, String effectId) {
        DurableContextFrame frame = require(input, Route.READ);
        var selected = result(input, effectId, READ);
        if (selected.isPresent()) return selected.orElseThrow();
        var retained = store.receipt(input.runId(), effectId, READ, input.frameRef());
        if (retained.isPresent()) return reduceRead(input, effectId, retained.orElseThrow());
        DurableEffectContext captured = nativeEffect(frame.origin(), effectId);
        DurableEffectContext effect = new DurableEffectContext(effectId, frame.work().deadline(),
                captured.invocationAuthority(), Optional.empty());
        // Only the original authority can distinguish a first not-started expiry from a lost source receipt.
        // A later clock alone never turns a previously dispatched UNKNOWN into EXPIRED.
        Observation observation = Objects.requireNonNull(authority.dispatch(frame.origin(), frame.work(), effect),
                "observation");
        String observationRef = documents.save(new ReadObservation(1, frame.origin(), frame.work(), input.frameRef(),
                effectId, observation));
        store.confirm(input.runId(), effectId, READ, input.frameRef(), observationRef);
        return reduceRead(input, effectId, observationRef);
    }

    /** Missing receipts remain unknown; this action never invents proof of non-execution. */
    public EffectReconcileOutcome<DurableContextContinuation> reconcileDispatch(DurableContextContinuation input,
            String effectId) {
        require(input, Route.READ);
        var selected = result(input, effectId, READ);
        if (selected.isPresent()) return new EffectReconcileOutcome.ConfirmedResult<>(selected.orElseThrow());
        var retained = store.receipt(input.runId(), effectId, READ, input.frameRef());
        if (retained.isPresent())
            return new EffectReconcileOutcome.ConfirmedResult<>(reduceRead(input, effectId, retained.orElseThrow()));
        DurableContextFrame frame=require(input,Route.READ);
        var effect=DurableEffectContext.capture(effectId,frame.work().deadline(),Optional.empty());
        var recovered=authority.recover(frame.origin(),frame.work(),effect);
        if(recovered.isPresent()){
            String observationRef=documents.save(new ReadObservation(1,frame.origin(),frame.work(),input.frameRef(),effectId,recovered.orElseThrow()));
            store.confirm(input.runId(),effectId,READ,input.frameRef(),observationRef);
            return new EffectReconcileOutcome.ConfirmedResult<>(reduceRead(input,effectId,observationRef));
        }
        return new EffectReconcileOutcome.StillUnknown<>();
    }

    public EffectRecoveryPlan recovery(DurableContextContinuation input) {
        Work work = require(input, Route.READ).work();
        return work.safeRereadBasisRef() == null
                ? EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(100), Duration.ofSeconds(30))
                : EffectRecoveryPlan.retry(3, Duration.ofMillis(100), Duration.ofSeconds(30));
    }

    public DurableContextContinuation recordResult(DurableContextContinuation input, String effectId) {
        DurableContextFrame frame = require(input, Route.RECORD);
        var selected = result(input, effectId, RECORD);
        if (selected.isPresent()) return selected.orElseThrow();
        ReadObservation observation = documents.read(frame.observationRef(), ReadObservation.class);
        validateRead(frame, frame.readEffectId(), observation);
        if (!store.receipt(input.runId(), frame.readEffectId(), READ, observation.controllerFrameRef())
                .filter(frame.observationRef()::equals).isPresent())
            throw new IllegalStateException("Context record has no original read receipt");
        authority.record(frame.origin(), frame.work(), frame.readEffectId(), frame.observationRef(),
                nativeEffect(frame.origin(), effectId));
        return confirm(input, effectId, RECORD, DurableContextFrame.loading(frame.origin()));
    }

    public DurableContextContinuation wake(DurableContextContinuation input, Wake wake,
            WaitOutcome waitOutcome, String effectId) {
        DurableContextFrame frame = require(input, Route.WAIT);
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
        return confirm(input, effectId, WAKE, DurableContextFrame.loading(frame.origin()));
    }

    private static void validateWake(DurableContextContinuation input, DurableWaitObservation observation, Wake wake) {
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

    private DurableContextContinuation reduceRead(DurableContextContinuation input, String effectId, String ref) {
        DurableContextFrame frame = require(input, Route.READ);
        ReadObservation observation = documents.read(ref, ReadObservation.class);
        if (!input.frameRef().equals(observation.controllerFrameRef()))
            throw new IllegalStateException("Context observation has another controller input");
        validateRead(frame, effectId, observation);
        return confirm(input, effectId, READ, new DurableContextFrame(1, frame.origin(), Route.RECORD,
                frame.work(), effectId, ref, null, null));
    }

    private static void validateRead(DurableContextFrame frame, String readEffectId, ReadObservation observed) {
        if (!frame.origin().equals(observed.origin()) || !frame.work().equals(observed.work())
                || !readEffectId.equals(observed.readEffectId()))
            throw new IllegalStateException("Context observation belongs to another original invocation");
    }

    private void validateChoice(Origin origin, Selection choice) {
        Objects.requireNonNull(choice, "selection");
        if (choice.work() != null && choice.work().deadline().isAfter(origin.deadline()))
            throw new IllegalArgumentException("Selected work extended the original Context deadline");
    }

    private DurableEffectContext nativeEffect(Origin origin, String effectId) {
        DurableEffectContext context = DurableEffectContext.capture(effectId, origin.deadline(), Optional.empty());
        var invocation = context.invocationAuthority().orElseThrow(
                () -> new IllegalStateException("Context action requires its original native Effect invocation"));
        if (!origin.runId().equals(invocation.runId()))
            throw new IllegalStateException("Context action has another native Run authority");
        return context;
    }

    private DurableContextFrame require(DurableContextContinuation input, Route expected) {
        DurableContextFrame frame = frame(Objects.requireNonNull(input, "input"));
        if (frame.route() != expected) throw new IllegalArgumentException("Unexpected Context route");
        return frame;
    }

    private Optional<DurableContextContinuation> result(DurableContextContinuation input, String effectId, String op) {
        return store.receipt(input.runId(), effectId, op + ":result", input.frameRef())
                .map(ref -> documents.read(ref, DurableContextContinuation.class)).map(value -> {
                    if (!input.runId().equals(value.runId()) || !frame(input).origin().equals(frame(value).origin()))
                        throw new IllegalStateException("Context result changed original identity");
                    return value;
                });
    }

    private DurableContextContinuation confirm(DurableContextContinuation input, String effectId, String op,
            DurableContextFrame next) {
        DurableContextContinuation result = checkpoint(next);
        store.confirm(input.runId(), effectId, op + ":result", input.frameRef(), documents.save(result));
        return result(input, effectId, op).orElseThrow();
    }

    private DurableContextContinuation checkpoint(DurableContextFrame frame) {
        return new DurableContextContinuation(frame.origin().runId(), documents.save(frame), frame.route().name(), frame.waitRequestId());
    }

    /** Receipt identity binds both the original source occurrence and its immutable result. */
    public record ReadObservation(int schemaVersion, Origin origin, Work work, String controllerFrameRef, String readEffectId,
            Observation observation) {
        public ReadObservation {
            if (schemaVersion != 1) throw new IllegalArgumentException("Unknown Context observation schema");
            Objects.requireNonNull(origin, "origin");
            Objects.requireNonNull(work, "work");
            controllerFrameRef = EvidenceDigests.require(controllerFrameRef);
            UUID.fromString(Objects.requireNonNull(readEffectId, "readEffectId"));
            Objects.requireNonNull(observation, "observation");
        }
    }
}
