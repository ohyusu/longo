package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.session.ContextStateResponse;
import io.github.ohyusu.longo.api.session.ContextWorkResponse;
import io.github.ohyusu.longo.api.session.MemoryScopeResponse;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.session.*;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Objects;

/**
 * Pure canonical version-one writer for complete typed observation and error envelopes.
 * Encoding preserves declarations; it does not authenticate them or create a read cut.
 * The returned byte length measures the full response, including its envelope and UTF-8 encoding.
 * @hidden
 */
public final class SessionObservationCodec {
    /**
     * Encodes the supplied original Context-work observation.
     *
     * @param value complete typed Context-work observation
     * @return bounded canonical work response and its actual byte length
     */
    public static CanonicalMaterial encode(ContextWorkResponse value) { return ContextWorkCodec.encode(value); }
    /**
     * Encodes the supplied Session Context-state observation.
     *
     * @param value complete typed Context-state observation
     * @return bounded canonical state response and its actual byte length
     */
    public static CanonicalMaterial encode(ContextStateResponse value) { return ContextWorkCodec.encode(value); }
    /**
     * Encodes the supplied complete Memory-scope observation.
     *
     * @param value complete typed Memory-scope observation
     * @return bounded canonical Memory response and its actual byte length
     */
    public static CanonicalMaterial encode(MemoryScopeResponse value){return MemoryCodec.encode(value);}

    /** Maximum complete observation response size; caller receive limits may be smaller. */
    public static final int MAX_BYTES = 4_194_304;

    private SessionObservationCodec() {}

    /**
     * Encodes one current child-work observation without admitting or adopting work.
     *
     * @param value complete typed observation of the original child work
     * @return bounded canonical child-work response and its actual byte length
     */
    public static CanonicalMaterial encode(ChildWorkResponse value) {return ChildWorkCodec.encode(value);}

    /**
     * Encodes the supplied parent-scope declaration and its supported profile offers.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(ParentScopeView value) {
        return bytes(map("apiVersion", "1", "scope", value.scope(), "readCut", cut(value.readCut()),
                "coverage", coverage(value.coverage()), "supportedProfiles", value.supportedProfiles().stream()
                        .map(p -> map("id", p.id(), "capabilities", p.capabilities().stream().map(Enum::name).toList(), "guarantees",
                                p.guarantees().stream().map(g -> map("id", g.id(), "version", n(g.version()))).toList()))
                        .toList()));
    }

    /**
     * Encodes the original command lookup status, coverage and optional original view.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(CommandLookup value) {
        var result = map("apiVersion", "1", "scope", value.scope(), "readCut", cut(value.readCut()),
                "coverage", coverage(value.coverage()), "status", value.status().name());
        value.commandView().ifPresent(v -> result.put("commandView", command(v)));
        return bytes(result);
    }

    /**
     * Encodes one Turn observation with its declared read cut.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(TurnResponse value) {
        return bytes(map("apiVersion", "1", "readCut", cut(value.readCut()), "turn", turn(value.turn())));
    }

    /**
     * Encodes a transient display projection with no durable read cut or recovery cursor.
     * @param value current optional preview for an already authorized Turn
     * @return bounded canonical response; closure never asserts a model or business outcome
     */
    public static CanonicalMaterial encode(ModelProgressResponse value) {
        var result = map("apiVersion", "1", "turnRef", turnRef(value.turnRef()));
        value.preview().ifPresent(preview -> result.put("preview", map(
                "observationId", preview.observationId(), "throughSequence", n(preview.throughSequence()),
                "text", preview.text(), "truncated", preview.truncated(), "observationClosed", preview.observationClosed())));
        return bytes(result);
    }

    /**
     * Encodes the exact pause gate, retained causes and source facts for one Turn.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(TurnPauseResponse value) {
        var source = map("kind", value.source().kind().name(), "causeRevision", n(value.source().causeRevision()),
                "observedAt", time(value.source().observedAt()), "stateRef", value.source().stateRef());
        value.source().executionRef().ifPresent(v -> source.put("executionRef", map("kind", v.kind().name(),
                v.kind() == TurnView.ExecutionRef.Kind.LOCAL ? "executionId" : "runId", v.id())));
        return bytes(map("apiVersion", "1", "readCut", cut(value.readCut()), "turnRef", turnRef(value.turnRef()),
                "gate", value.gate().name(), "activeCauses", value.activeCauses().stream().map(PauseControlCodec::cause).toList(),
                "systemBlocked", value.systemBlocked(), "source", source));
    }

    /**
     * Encodes the exact configuration, its digest and the declared read cut.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(SessionConfigurationResponse value) {
        return bytes(map("apiVersion", "1", "readCut", cut(value.readCut()),
                "configuration", SessionConfigurationCodec.value(value.configuration()),
                "configurationRef", value.configuration().digest()));
    }

    /**
     * Encodes one Interaction observation with its declared read cut.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(InteractionResponse value) {
        return bytes(map("apiVersion", "1", "readCut", cut(value.readCut()), "interaction", interaction(value.interaction())));
    }

    /**
     * Encodes the captured Session snapshot and its bounded collection references.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(SessionSnapshot value) {
        var c = value.collections();
        return bytes(map("apiVersion", "1", "snapshotRef", value.snapshotRef(), "sessionRef", session(value.sessionRef()),
                "readCut", cut(value.readCut()), "lifecycle", value.lifecycle().name(), "configRevision", n(value.configRevision()),
                "historyHead", n(value.historyHead()), "collections", map("commands", collection(c.commands()),
                        "turns", collection(c.turns()), "interactions", collection(c.interactions())),
                "tailCursor", value.tailCursor(), "expiresAt", time(value.expiresAt())));
    }

    /**
     * Encodes a page from the original immutable snapshot collection.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(SnapshotPage value) {
        var result = map("snapshotRef", value.snapshotRef(), "collection", value.collection(), "readCut", cut(value.readCut()));
        if (value instanceof SnapshotPage.Commands p) {
            result.put("items", p.items().stream().map(SessionObservationCodec::command).toList());
        } else if (value instanceof SnapshotPage.Turns p) {
            result.put("items", p.items().stream().map(SessionObservationCodec::turn).toList());
        } else if (value instanceof SnapshotPage.Interactions p) {
            result.put("items", p.items().stream().map(SessionObservationCodec::interaction).toList());
        } else {
            throw new IllegalStateException("Unknown snapshot page");
        }
        value.nextPageRef().ifPresent(v -> result.put("nextPageRef", v));
        return bytes(result);
    }

    /**
     * Encodes an output collection page without resolving referenced content.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(OutputPage value) {
        var result = map("apiVersion", "1", "collectionRef", value.collectionRef(), "readCut", cut(value.readCut()),
                "items", value.items().stream().map(o -> map("outputId", o.outputId(), "kind", o.kind().name(),
                        "contentRef", o.contentRef(), "byteLength", n(o.byteLength()), "mediaType", o.mediaType())).toList());
        value.nextPageRef().ifPresent(v -> result.put("nextPageRef", v));
        return bytes(result);
    }

    /**
     * Encodes an effect collection page without adopting or reconciling its evidence.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(EffectPage value) {
        var result = map("apiVersion", "1", "collectionRef", value.collectionRef(), "readCut", cut(value.readCut()),
                "items", value.items().stream().map(e -> map("operationRef",
                        map("scope", e.operationRef().scope(), "operationId", e.operationRef().operationId()),
                        "revision", n(e.revision()), "effectKind", e.effectKind().name(),
                        "effectKnowledge", e.effectKnowledge().name(), "dispatchKnowledge", e.dispatchKnowledge().name(),
                        "evidenceRefs", e.evidenceRefs())).toList());
        value.nextPageRef().ifPresent(v -> result.put("nextPageRef", v));
        return bytes(result);
    }

    /**
     * Encodes the complete visible event prefix and its continuation cursor.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(EventPage value) {
        return bytes(map("apiVersion", "1", "sessionRef", session(value.sessionRef()), "viewRef", value.viewRef(),
                "readCut", cut(value.readCut()), "events", value.events().stream().map(SessionObservationCodec::event).toList(),
                "nextCursor", value.nextCursor(), "coverage", map("kind", "COMPLETE_VISIBLE_PREFIX",
                        "throughSequence", n(value.throughSequence()))));
    }

    /**
     * Encodes the original error declaration without changing its admission knowledge.
     *
     * @param value original immutable typed declaration
     * @return canonical complete response and its actual UTF-8 byte length
     */
    public static CanonicalMaterial encode(ErrorInfo value) {
        var error = map("code", value.code(), "phase", value.phase().name(), "admissionKnowledge", value.admissionKnowledge().name(),
                "recovery", value.recovery().stream().map(r -> map("kind", r.kind().name())).toList());
        value.message().ifPresent(v -> error.put("message", v));
        value.diagnosticRef().ifPresent(v -> error.put("diagnosticRef", v));
        value.commandRef().ifPresent(v -> error.put("commandRef", commandRef(v)));
        return bytes(map("apiVersion", "1", "reply", "error", "error", error));
    }

    private static Object command(CommandView value) {
        var result = map("receipt", CommandReceiptCodec.receiptNode(value.receipt()));
        value.control().ifPresent(v -> result.put("control", control(v)));
        return result;
    }

    private static Object control(ControlObservation value) {
        Object target;
        if (value.target() instanceof CommandReceipt.PauseCauseTargeted t) {
            target = map("type", "PAUSE_CAUSE", "turnRef", turnRef(t.turnRef()), "causeRef", PauseControlCodec.cause(t.causeRef()));
        } else if (value.target() instanceof CommandReceipt.TurnTargeted t) {
            target = map("type", "TURN", "turnRef", turnRef(t.turnRef()));
        } else if (value.target() instanceof CommandReceipt.InteractionTargeted t) {
            target = map("type", "INTERACTION", "interactionRef", interactionRef(t.interactionRef()));
        } else if (value.target() instanceof CommandReceipt.SessionBoundaryTargeted t) {
            target = map("type", "SESSION_BOUNDARY", "sessionRef", session(t.sessionRef()), "boundary", t.boundary().name());
        } else {
            throw new IllegalStateException("Invalid control target");
        }
        var a = value.application();
        var application = map("state", a.state().name());
        a.reasonCode().ifPresent(v -> application.put("reasonCode", v));
        a.diagnosticRef().ifPresent(v -> application.put("diagnosticRef", v));
        a.basis().ifPresent(v -> application.put("basis", v.name()));
        a.observedAt().ifPresent(v -> application.put("observedAt", time(v)));
        a.evidenceRef().ifPresent(v -> application.put("evidenceRef", v));
        return map("commandRef", commandRef(value.commandRef()), "revision", n(value.revision()), "target", target,
                "application", application);
    }

    static Object turn(TurnView value) {
        var b = value.binding();
        var binding = map("kind", b.kind().name());
        b.boundAt().ifPresent(v -> binding.put("boundAt", time(v)));
        b.historyHead().ifPresent(v -> binding.put("historyHead", n(v)));
        b.executionRef().ifPresent(v -> binding.put("executionRef", map("kind", v.kind().name(),
                v.kind() == TurnView.ExecutionRef.Kind.LOCAL ? "executionId" : "runId", v.id())));
        var p = value.progress();
        var progress = map("state", p.state().name());
        if (p.state() == TurnView.Progress.State.WAITING) {
            progress.put("interactionRefs", p.interactionRefs().stream().map(SessionObservationCodec::interactionRef).toList());
        }
        p.reasonCode().ifPresent(v -> progress.put("reasonCode", v));
        p.termination().ifPresent(v -> {
            var terminal = map("reason", v.reason().name(), "at", time(v.at()));
            v.code().ifPresent(code -> terminal.put("code", code));
            v.causalCommandRef().ifPresent(ref -> terminal.put("causalCommandRef", commandRef(ref)));
            progress.put("termination", terminal);
        });
        var v = value.verification();
        var verification = map("state", v.state().name());
        v.evidenceRef().ifPresent(ref -> verification.put("evidenceRef", ref));
        v.at().ifPresent(at -> verification.put("at", time(at)));
        v.reasonCode().ifPresent(reason -> verification.put("reasonCode", reason));
        var d = value.delivery();
        var delivery = map("state", d.state().name());
        d.evidenceRef().ifPresent(ref -> delivery.put("evidenceRef", ref));
        d.at().ifPresent(at -> delivery.put("at", time(at)));
        d.reasonCode().ifPresent(reason -> delivery.put("reasonCode", reason));
        var e = value.effects();
        var result = map("turnRef", turnRef(value.turnRef()), "submitCommandRef", commandRef(value.submitCommandRef()),
                "revision", n(value.revision()), "acceptedAt", time(value.acceptedAt()), "binding", binding, "progress", progress,
                "outputs", map("count", n(value.outputs().count()), "collectionRef", value.outputs().collectionRef()),
                "effects", map("coverage", e.coverage().name(), "knownApplied", n(e.knownApplied()),
                        "knownNotApplied", n(e.knownNotApplied()), "unknown", n(e.unknown()), "pending", n(e.pending()),
                        "collectionRef", e.collectionRef()), "verification", verification, "delivery", delivery);
        value.publication().ifPresent(publication -> result.put("publication", publication(publication)));
        return result;
    }

    private static Object publication(TurnView.Publication value) {
        var result = map("schema", "cfa.turn-publication-view/1", "state", value.state().name());
        if (value instanceof TurnView.Publication.Sealed sealed) {
            result.put("sealedSequence", n(sealed.sealedSequence()));
            result.put("historyHead", n(sealed.historyHead()));
            result.put("publishedAt", time(sealed.publishedAt()));
            result.put("evidenceRef", sealed.evidenceRef());
            var foreground = map("reason", sealed.foregroundResult().reason().name());
            sealed.foregroundResult().code().ifPresent(code -> foreground.put("code", code));
            result.put("foregroundResult", foreground);
        }
        return result;
    }

    private static Object interaction(InteractionView value) {
        var result = map("interactionRef", interactionRef(value.interactionRef()), "revision", n(value.revision()),
                "preparedCallRef", value.preparedCallRef(), "preparedCallViewRef", value.preparedCallViewRef(),
                "deadline", time(value.deadline()), "state", value.state().name());
        value.responseCommandRef().ifPresent(v -> result.put("responseCommandRef", commandRef(v)));
        return result;
    }

    private static Object event(SessionEvent value) {
        var s = value.subject();
        var subject = map("type", s.type().name());
        s.commandRef().ifPresent(v -> subject.put("commandRef", commandRef(v)));
        s.turnRef().ifPresent(v -> subject.put("turnRef", turnRef(v)));
        s.interactionRef().ifPresent(v -> subject.put("interactionRef", interactionRef(v)));
        s.sessionRef().ifPresent(v -> subject.put("sessionRef", session(v)));
        return map("sequence", n(value.sequence()), "revision", n(value.revision()), "kind", value.kind().name(),
                "subject", subject, "observationRef", value.observationRef());
    }

    static Object cut(ReadCut value) {
        return map("scope", value.scope(), "revision", n(value.revision()), "viewRef", value.viewRef(), "observedAt", time(value.observedAt()));
    }

    private static Object coverage(ReceiptCoverage value) {
        return map("kind", value.kind(), "throughRevision", n(value.throughRevision()));
    }

    private static Object collection(SessionSnapshot.Collection value) {
        return map("count", n(value.count()), "firstPageRef", value.firstPageRef());
    }

    static Object session(SessionRef value) {
        return map("scope", value.scope(), "sessionId", value.sessionId());
    }

    static Object turnRef(TurnRef value) {
        return map("sessionRef", session(value.sessionRef()), "turnId", value.turnId());
    }

    private static Object interactionRef(InteractionRef value) {
        return map("turnRef", turnRef(value.turnRef()), "interactionId", value.interactionId());
    }

    static Object commandRef(CommandRef value) {
        return map("scope", value.scope(), "commandId", value.commandId());
    }

    private static String n(long value) {
        return Long.toString(WireScalars.wideUInt(value, "count"));
    }

    private static String time(Instant value) {
        return WireScalars.microInstant(value);
    }

    private static Map<String, Object> map(Object... entries) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < entries.length; i += 2) {
            result.put((String) entries[i], entries[i + 1]);
        }
        return result;
    }

    private static CanonicalMaterial bytes(Object value) {
        return new CanonicalMaterial(RestrictedJcs.encode(node(value), MAX_BYTES));
    }

    private static RestrictedJcs.Value node(Object value) {
        Objects.requireNonNull(value, "observation value");
        if (value instanceof RestrictedJcs.Value encoded) {
            return encoded;
        }
        if (value instanceof Boolean bool) return RestrictedJcs.bool(bool);
        if (value instanceof String text) {
            return RestrictedJcs.string(text);
        }
        if (value instanceof List<?> values) {
            return RestrictedJcs.array(values.stream().map(SessionObservationCodec::node).toList());
        }
        if (value instanceof Map<?, ?> values) {
            Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
            values.forEach((key, member) -> fields.put((String) key, node(member)));
            return RestrictedJcs.object(fields);
        }
        throw new IllegalArgumentException("Unexpected observation primitive");
    }
}
