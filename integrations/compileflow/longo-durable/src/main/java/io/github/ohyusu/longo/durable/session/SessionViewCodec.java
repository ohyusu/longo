package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.session.ReadCut;
import io.github.ohyusu.longo.api.session.TurnView;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.session.TurnResponse;
import io.github.ohyusu.longo.api.session.TurnView.*;
import io.github.ohyusu.longo.api.wire.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared first-party observation projection for HTTP and immutable snapshot pages.
 * @hidden
 */
public final class SessionViewCodec {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private SessionViewCodec() {
    }

    /**
     * @param receipt original accepted command receipt
     * @param control control application observation selected by the authority at the same read cut
     * @return original receipt with its same-cut mutable control observation, when present
     */
    public static Object commandValue(CommandReceipt receipt, Optional<ControlView> control) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("receipt", JSON.readTree(CommandReceiptCodec.encode(receipt).bytes()));
        control.ifPresent(value -> command.put("control", control(receipt, value)));
        return command;
    }

    /**
     * @param value closed observation value produced by trusted typed projections
     * @return JSON bytes for this closed observation projection, never arbitrary runtime objects
     */
    public static byte[] encode(Object value) {
        return JSON.writeValueAsBytes(value);
    }

    /**
     * Projects control application knowledge against the exact target retained by its original receipt.
     *
     * @param receipt accepted control receipt containing the original target identity
     * @param view same-cut control application observation and its supporting evidence
     * @return wire-shaped control observation with the target and application knowledge kept separate
     * @throws IllegalStateException if the receipt contains no supported control target
     */
    public static Object control(CommandReceipt receipt, ControlView view) {
        Map<String, Object> application = new LinkedHashMap<>();
        application.put("state", view.application().name());
        switch (view.application()) {
            case UNKNOWN -> application.put("reasonCode", WireScalars.opaqueRef(view.code(), "reasonCode"));
            case APPLIED, NOT_APPLIED -> {
                application.put("basis", view.basis().orElseThrow());
                application.put("observedAt", WireScalars.microInstant(view.observedAt().orElseThrow()));
                application.put("evidenceRef", view.evidenceRef().orElseThrow());
            }
            case PENDING -> {
            }
        }
        Object target;
        if (receipt.result() instanceof CommandReceipt.TurnTargeted value) {
            target = Map.of("type", "TURN", "turnRef", ref(value.turnRef()));
        } else if (receipt.result() instanceof CommandReceipt.PauseCauseTargeted value) {
            target = Map.of("type", "PAUSE_CAUSE", "turnRef", ref(value.turnRef()), "causeRef",
                    Map.of("turnRef", ref(value.causeRef().turnRef()), "pauseCommandRef", ref(value.causeRef().pauseCommandRef())));
        } else if (receipt.result() instanceof CommandReceipt.InteractionTargeted value) {
            target = Map.of("type", "INTERACTION", "interactionRef",
                    Map.of("turnRef", ref(value.interactionRef().turnRef()), "interactionId",
                            value.interactionRef().interactionId()));
        } else if (receipt.result() instanceof CommandReceipt.SessionBoundaryTargeted value) {
            target = Map.of("type", "SESSION_BOUNDARY", "sessionRef", ref(value.sessionRef()), "boundary",
                    value.boundary().name());
        } else {
            throw new IllegalStateException("Control has no control target");
        }
        return Map.of("commandRef", ref(receipt.commandRef()), "revision", count(view.revision()), "target", target,
                "application", application);
    }

    /**
     * Projects the already authorized Turn view, retaining separate binding, progress, output and effect facts.
     *
     * @param view authority-selected Turn observation at one read cut
     * @return wire-shaped Turn observation; verification and delivery are not inferred from execution progress
     */
    public static Map<String, Object> turnValue(io.github.ohyusu.longo.durable.session.TurnView view) {
        var binding = view.binding().map(b -> Binding.bound(b.boundAt(), b.historyHead(),
                ExecutionRef.durable(b.executionId()))).orElseGet(Binding::unbound);
        var progress = switch (view.state()) {
            case QUEUED -> Progress.queued();
            case RUNNING -> Progress.running();
            case WAITING -> Progress.waiting(view.waitingInteractions());
            case BLOCKED_CHILD_WORK -> Progress.blocked("CHILD_WORK_UNSETTLED");
            case BLOCKED_EFFECT_REVIEW -> Progress.blocked("EFFECT_REVIEW_REQUIRED");
            case TERMINAL -> Progress.terminal(Termination.of(
                    Termination.Reason.valueOf(view.termination().orElseThrow().name()),
                    view.terminalAt().orElseThrow(), Optional.empty(), Optional.empty()));
        };
        var effects = view.effects();
        var turn = TurnView.of(view.ref(),
                view.submitReceipt().commandRef(), view.revision(), view.acceptedAt(), binding, progress,
                OutputCollection.of(view.outputs().totalCount(), view.outputs().collectionRef()),
                EffectCollection.of(EffectCollection.Coverage.valueOf(effects.coverage()),
                        effects.knownApplied(), effects.knownNotApplied(), effects.unknown(), effects.pending(),
                        effects.collectionRef()), Verification.notRequested(), Delivery.notRequested(), view.publication());
        var cut = view.readCut();
        var response = TurnResponse.of(ReadCut.of(
                cut.scope(), cut.revision(), cut.viewRef(), cut.observedAt()), turn);
        // The public writer owns Turn shape and scalar semantics in every publication state.
        var encoded = JSON.readTree(SessionObservationCodec.encode(response).bytes()).get("turn");
        Map<String, Object> result = new LinkedHashMap<>();
        encoded.properties().forEach(entry -> result.put(entry.getKey(), entry.getValue()));
        return result;
    }

    /**
     * Encodes the exact read boundary and permission-view identity.
     *
     * @param cut authority scope, revision, permission view and observation instant
     * @return wire-shaped read cut with an exact decimal revision and microsecond timestamp
     */
    public static Object cut(io.github.ohyusu.longo.durable.session.ReadCut cut) {
        return Map.of("scope", cut.scope(), "revision", count(cut.revision()), "viewRef", cut.viewRef(), "observedAt",
                WireScalars.microInstant(cut.observedAt()));
    }

    public static Object ref(SessionRef ref) {
        return Map.of("scope", ref.scope(), "sessionId", ref.sessionId());
    }

    public static Object ref(TurnRef ref) {
        return Map.of("sessionRef", ref(ref.sessionRef()), "turnId", ref.turnId());
    }

    public static Object ref(CommandRef ref) {
        return Map.of("scope", ref.scope(), "commandId", ref.commandId());
    }

    private static String count(long value) {
        return Long.toString(value);
    }
}
