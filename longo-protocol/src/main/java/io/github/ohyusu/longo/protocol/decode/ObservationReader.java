package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.profile.ProfileOffer;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.protocol.json.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;

/**
 * Bounded, closed version-one observation reader. Values are declarations, not authority proof.
 * The caller must verify the authenticated route, original target, cut and cursor context.
 * This reader never rewrites acceptance, retries commands or treats empty PARTIAL effects as absence.
 * @hidden
 */
public final class ObservationReader {
    /**
     * Maximum original byte length accepted for one observation, including an already parsed document.
     */
    public static final int MAX_BYTES = 4_194_304;

    private ObservationReader() {
    }

    /**
     * Reads a complete bounded parent-scope body and validates its scope, read cut, receipt coverage and supported profile offers.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return locally valid parent-scope declarations requiring authenticated scope and cut verification
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static ParentScopeView parentScope(byte[] bytes) {
        return parentScope(document(bytes));
    }

    /**
     * Reads scope, read cut, receipt coverage and supported profile offers from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return locally valid parent-scope declarations requiring authenticated scope and cut verification
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static ParentScopeView parentScope(RawJsonDocument document) {
        return read(document, ObservationReader::parent);
    }

    /**
     * Reads a complete bounded command-lookup body and validates its lookup status, receipt coverage and any original command view.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return lookup declarations whose admission meaning requires verified scope, cut and coverage
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static CommandLookup commandLookup(byte[] bytes) {
        return commandLookup(document(bytes));
    }

    /**
     * Reads lookup status, receipt coverage and any original command view from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return lookup declarations whose admission meaning requires verified scope, cut and coverage
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static CommandLookup commandLookup(RawJsonDocument document) {
        return read(document, ObservationReader::lookup);
    }

    /**
     * Reads a complete bounded Turn body and validates its Turn identity, binding, progress, output, effect, verification and delivery declarations.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return Turn observation with its declared read cut, without execution or business-outcome proof
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static TurnResponse turn(byte[] bytes) {
        return turn(document(bytes));
    }

    /**
     * Reads Turn identity, binding, progress, output, effect, verification and delivery declarations from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return Turn observation with its declared read cut, without execution or business-outcome proof
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static TurnResponse turn(RawJsonDocument document) {
        return read(document, o -> {
            fields(o, "apiVersion readCut turn", "");
            version(o);
            return TurnResponse.of(cut(object(o, "readCut")), turnValue(object(o, "turn")));
        });
    }

    /**
     * Reads a bounded transient model preview, without a durable cut or outcome interpretation.
     * @param bytes complete strict UTF-8 JSON response
     * @return locally valid preview whose original Turn must still match the authenticated route
     */
    public static ModelProgressResponse modelProgress(byte[] bytes) { return modelProgress(document(bytes)); }

    /**
     * Reads a transient preview from an already bounded document.
     * @param document original parsed response
     * @return current optional text prefix; observation closure never means final completion
     */
    public static ModelProgressResponse modelProgress(RawJsonDocument document) {
        return read(document, o -> {
            fields(o, "apiVersion turnRef", "preview");
            version(o);
            var preview = JsonFields.optional(o, "preview").map(value -> {
                var p = JsonFields.object(value);
                fields(p, "observationId throughSequence text truncated observationClosed", "");
                var truncated = JsonFields.required(p, "truncated");
                var closed = JsonFields.required(p, "observationClosed");
                if (!(truncated instanceof RawJsonValue.BooleanValue truncation)
                        || !(closed instanceof RawJsonValue.BooleanValue closure)) throw invalid();
                return new ModelProgressResponse.Preview(text(p, "observationId"), count(p, "throughSequence"),
                        text(p, "text"), truncation.value(), closure.value());
            });
            return new ModelProgressResponse(turnRef(object(o, "turnRef")), preview);
        });
    }


    /**
     * Reads a complete bounded interaction body and validates its interaction identity, prepared-call references, deadline and response state.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return interaction observation with its declared cut, without approval or response authority
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static InteractionResponse interaction(byte[] bytes) {
        return interaction(document(bytes));
    }

    /**
     * Reads interaction identity, prepared-call references, deadline and response state from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return interaction observation with its declared cut, without approval or response authority
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static InteractionResponse interaction(RawJsonDocument document) {
        return read(document, o -> {
            fields(o, "apiVersion readCut interaction", "");
            version(o);
            return InteractionResponse.of(cut(object(o, "readCut")), interactionValue(object(o, "interaction")));
        });
    }

    /**
     * Reads a complete bounded pause-state body and validates its Turn gate, active user causes, system block and pause-state source.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return pause-state declarations without authority to release any cause
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static TurnPauseResponse pauseState(byte[] bytes) { return pauseState(document(bytes)); }
    /**
     * Reads Turn gate, active user causes, system block and pause-state source from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return pause-state declarations without authority to release any cause
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static TurnPauseResponse pauseState(RawJsonDocument document) {
        return read(document, o -> {
            fields(o,"apiVersion readCut turnRef gate activeCauses systemBlocked source",""); version(o);
            var source=object(o,"source"); fields(source,"kind causeRevision observedAt stateRef","executionRef");
            Optional<TurnView.ExecutionRef> execution = JsonFields.optional(source,"executionRef").map(value -> {
                var ref=JsonFields.object(value); var kind=tag(ref,"kind",TurnView.ExecutionRef.Kind.class);
                String name=kind==TurnView.ExecutionRef.Kind.LOCAL ? "executionId" : "runId";
                fields(ref,"kind "+name,""); return TurnView.ExecutionRef.of(kind,text(ref,name));
            });
            var blocked=JsonFields.required(o,"systemBlocked");
            if (!(blocked instanceof RawJsonValue.BooleanValue flag)) throw invalid();
            return new TurnPauseResponse(cut(object(o,"readCut")),turnRef(object(o,"turnRef")),
                    tag(o,"gate",TurnPauseResponse.Gate.class),list(o,"activeCauses",1024,PauseControlReader::cause),flag.value(),
                    new TurnPauseResponse.Source(tag(source,"kind",TurnPauseResponse.Source.Kind.class),count(source,"causeRevision"),
                            time(source,"observedAt"),text(source,"stateRef"),execution));
        });
    }

    /**
     * Reads a complete bounded configuration body and validates its configuration snapshot, its canonical digest and the declared read cut.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return locally consistent configuration observation without retained-ancestry or current-authorization proof
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static SessionConfigurationResponse configuration(byte[] bytes) {
        return configuration(document(bytes));
    }

    /**
     * Reads configuration snapshot, its canonical digest and the declared read cut from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return locally consistent configuration observation without retained-ancestry or current-authorization proof
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static SessionConfigurationResponse configuration(RawJsonDocument document) {
        return read(document, o -> {
            fields(o, "apiVersion readCut configuration configurationRef", "");
            version(o);
            return new SessionConfigurationResponse(cut(object(o, "readCut")),
                    SessionConfigurationReader.configuration(object(o, "configuration"), text(o, "configurationRef")));
        });
    }

    /**
     * Reads a complete bounded snapshot-manifest body and validates its Session identity, lifecycle, collection references, expiry and tail cursor.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return snapshot manifest declarations; no collection page or referenced material is fetched
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static SessionSnapshot snapshot(byte[] bytes) {
        return snapshot(document(bytes));
    }

    /**
     * Reads Session identity, lifecycle, collection references, expiry and tail cursor from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return snapshot manifest declarations; no collection page or referenced material is fetched
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static SessionSnapshot snapshot(RawJsonDocument document) {
        return read(document, ObservationReader::manifest);
    }

    /**
     * Reads a complete bounded snapshot-page body and validates its one closed commands, Turns or interactions page with at most 100 items.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return typed page retaining its snapshot reference, declared cut and optional next-page reference
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static SnapshotPage snapshotPage(byte[] bytes) {
        return snapshotPage(document(bytes));
    }

    /**
     * Reads one closed commands, Turns or interactions page with at most 100 items from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return typed page retaining its snapshot reference, declared cut and optional next-page reference
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static SnapshotPage snapshotPage(RawJsonDocument document) {
        return read(document, ObservationReader::page);
    }

    /**
     * Reads a complete bounded output-page body and validates its output references, collection identity and optional next-page reference.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return bounded output-page declarations without fetching or authorizing access to any content
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static OutputPage outputs(byte[] bytes) {
        return outputs(document(bytes));
    }

    /**
     * Reads output references, collection identity and optional next-page reference from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return bounded output-page declarations without fetching or authorizing access to any content
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static OutputPage outputs(RawJsonDocument document) {
        return read(document, o -> {
            fields(o, "apiVersion collectionRef readCut items", "nextPageRef");
            version(o);
            return OutputPage.of(text(o, "collectionRef"), cut(object(o, "readCut")),
                    list(o, "items", 100, ObservationReader::output), optionalText(o, "nextPageRef"));
        });
    }

    /**
     * Reads a complete bounded effect-page body and validates its effect and dispatch knowledge, evidence references and collection identity.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return bounded effect-page declarations; an empty page alone does not establish absence of effects
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static EffectPage effects(byte[] bytes) {
        return effects(document(bytes));
    }

    /**
     * Reads effect and dispatch knowledge, evidence references and collection identity from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return bounded effect-page declarations; an empty page alone does not establish absence of effects
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static EffectPage effects(RawJsonDocument document) {
        return read(document, o -> {
            fields(o, "apiVersion collectionRef readCut items", "nextPageRef");
            version(o);
            return EffectPage.of(text(o, "collectionRef"), cut(object(o, "readCut")),
                    list(o, "items", 100, ObservationReader::effect), optionalText(o, "nextPageRef"));
        });
    }

    /**
     * Reads a complete bounded event-page body and validates its Session events, next cursor and declared complete visible-prefix coverage.
     *
     * @param bytes complete original strict UTF-8 JSON observation body
     * @return bounded event-page declarations requiring verification against the original cursor and view context
     * @throws ObservationReadException when the byte bound, syntax, shape or supported semantics fail
     */
    public static EventPage events(byte[] bytes) {
        return events(document(bytes));
    }

    /**
     * Reads Session events, next cursor and declared complete visible-prefix coverage from an already strictly parsed document.
     * The original byte length is checked against {@link #MAX_BYTES}; the body is neither reparsed nor normalized.
     *
     * @param document complete document produced by the bounded strict JSON reader
     * @return bounded event-page declarations requiring verification against the original cursor and view context
     * @throws ObservationReadException when the byte bound, shape or supported semantics fail
     */
    public static EventPage events(RawJsonDocument document) {
        return read(document, ObservationReader::eventPage);
    }

    private static ParentScopeView parent(RawJsonValue.ObjectValue o) {
        fields(o, "apiVersion scope readCut coverage supportedProfiles", "");
        version(o);
        return ParentScopeView.of(text(o, "scope"), cut(object(o, "readCut")), coverage(object(o, "coverage")),
                list(o, "supportedProfiles", 64, ObservationReader::offer));
    }

    private static ProfileOffer offer(RawJsonValue.ObjectValue o) {
        fields(o, "id capabilities guarantees", "");
        try {
            return ProfileReaderV1.readOffer(o);
        } catch (ProfileReadException failure) {
            if (failure.reason() == ProfileReadException.Reason.INVALID_OFFER) {
                // Preserve observations' unsupported-required-field category for nested offers.
                list(o, "guarantees", 64, guarantee -> {
                    fields(guarantee, "id version", "");
                    return guarantee;
                });
            }
            throw failure;
        }
    }

    private static ReceiptCoverage coverage(RawJsonValue.ObjectValue o) {
        fields(o, "kind throughRevision", "");
        constant(o, "kind", "COMPLETE_FOR_SCOPE");
        return ReceiptCoverage.of(count(o, "throughRevision"));
    }

    private static CommandLookup lookup(RawJsonValue.ObjectValue o) {
        CommandLookup.Status status = tag(o, "status", CommandLookup.Status.class);
        fields(o,
                status == CommandLookup.Status.FOUND
                ? "apiVersion status scope readCut coverage commandView"
                : "apiVersion status scope readCut coverage", "");
        version(o);
        return CommandLookup.of(status, text(o, "scope"), cut(object(o, "readCut")), coverage(object(o, "coverage")),
                status == CommandLookup.Status.FOUND ? Optional.of(command(object(o, "commandView"))) : Optional.empty());
    }

    private static CommandView command(RawJsonValue.ObjectValue o) {
        fields(o, "receipt", "control");
        return CommandView.of(CommandReceiptReader.read(object(o, "receipt")),
                o
                    .member("control")
                    .map(v -> control(JsonFields.object(v))));
    }

    private static ControlObservation control(RawJsonValue.ObjectValue o) {
        fields(o, "commandRef revision target application", "");
        RawJsonValue.ObjectValue target = object(o, "target");
        CommandReceipt.Result result;
        switch (text(target, "type")) {
            case "PAUSE_CAUSE" -> {
                fields(target,"type turnRef causeRef","");
                result=CommandReceipt.PauseCauseTargeted.of(turnRef(object(target,"turnRef")),PauseControlReader.cause(object(target,"causeRef")));
            }
            case "TURN" -> {
                fields(target, "type turnRef", "");
                result = CommandReceipt.TurnTargeted.of(turnRef(object(target, "turnRef")));
            }
            case "INTERACTION" -> {
                fields(target, "type interactionRef", "");
                result = CommandReceipt.InteractionTargeted.of(interactionRef(object(target, "interactionRef")));
            }
            case "SESSION_BOUNDARY" -> {
                fields(target, "type sessionRef boundary", "");
                result = CommandReceipt.SessionBoundaryTargeted.of(session(object(target, "sessionRef")),
                        tag(target, "boundary", CommandReceipt.Boundary.class));
            }
            default -> throw unsupported();
        }
        return ControlObservation.of(commandRef(object(o, "commandRef")), positive(o, "revision"), result,
                application(object(o, "application")));
    }

    private static ControlObservation.Application application(RawJsonValue.ObjectValue o) {
        var state = tag(o, "state", ControlObservation.Application.State.class);
        return switch (state) {
            case PENDING -> {
                fields(o, "state", "");
                yield ControlObservation.Application.of(state, Optional.empty(), Optional.empty(), Optional.empty(),
                        Optional.empty(), Optional.empty());
            }
            case UNKNOWN -> {
                fields(o, "state reasonCode", "diagnosticRef");
                yield ControlObservation.Application.of(state, Optional.of(text(o, "reasonCode")),
                        optionalText(o, "diagnosticRef"), Optional.empty(), Optional.empty(), Optional.empty());
            }
            case APPLIED, NOT_APPLIED -> {
                fields(o, "state basis observedAt evidenceRef", "");
                yield ControlObservation.Application.of(state, Optional.empty(), Optional.empty(),
                        Optional.of(tag(o, "basis", ControlObservation.Application.Basis.class)),
                        Optional.of(time(o, "observedAt")), Optional.of(text(o, "evidenceRef")));
            }
        };
    }

    static TurnView turnValue(RawJsonValue.ObjectValue o) {
        fields(o, "turnRef submitCommandRef revision acceptedAt binding progress outputs effects verification delivery",
                "publication");
        RawJsonValue.ObjectValue outputs = object(o, "outputs"), effects = object(o, "effects");
        fields(outputs, "count collectionRef", "");
        fields(effects, "coverage knownApplied knownNotApplied unknown pending collectionRef", "");
        return TurnView.of(turnRef(object(o, "turnRef")), commandRef(object(o, "submitCommandRef")),
                positive(o, "revision"), time(o, "acceptedAt"), binding(object(o, "binding")),
                progress(object(o, "progress")),
                TurnView.OutputCollection.of(count(outputs, "count"), text(outputs, "collectionRef")),
                TurnView.EffectCollection.of(tag(effects, "coverage", TurnView.EffectCollection.Coverage.class),
                        count(effects, "knownApplied"), count(effects, "knownNotApplied"), count(effects, "unknown"),
                        count(effects, "pending"), text(effects, "collectionRef")),
                verification(object(o, "verification")), delivery(object(o, "delivery")),
                o.member("publication").map(value -> publication(JsonFields.object(value))));
    }

    private static TurnView.Publication publication(RawJsonValue.ObjectValue o) {
        constant(o, "schema", "cfa.turn-publication-view/1");
        var state = tag(o, "state", TurnView.Publication.State.class);
        if (state == TurnView.Publication.State.OPEN) {
            fields(o, "schema state", "");
            return TurnView.Publication.open();
        }
        fields(o, "schema state sealedSequence historyHead publishedAt evidenceRef foregroundResult", "");
        var result = object(o, "foregroundResult");
        fields(result, "reason", "code");
        return TurnView.Publication.sealed(count(o, "sealedSequence"), count(o, "historyHead"),
                time(o, "publishedAt"), text(o, "evidenceRef"), new TurnView.Publication.ForegroundResult(
                        tag(result, "reason", TurnView.Publication.Reason.class), optionalText(result, "code")));
    }

    private static TurnView.Binding binding(RawJsonValue.ObjectValue o) {
        var kind = tag(o, "kind", TurnView.Binding.Kind.class);
        if (kind == TurnView.Binding.Kind.UNBOUND) {
            fields(o, "kind", "");
            return TurnView.Binding.of(kind, Optional.empty(), Optional.empty(), Optional.empty());
        }
        fields(o, "kind boundAt historyHead executionRef", "");
        RawJsonValue.ObjectValue e = object(o, "executionRef");
        var ek = tag(e, "kind", TurnView.ExecutionRef.Kind.class);
        String id = ek == TurnView.ExecutionRef.Kind.LOCAL ? "executionId" : "runId";
        fields(e, "kind " + id, "");
        return TurnView.Binding.of(kind, Optional.of(time(o, "boundAt")), Optional.of(count(o, "historyHead")),
                Optional.of(TurnView.ExecutionRef.of(ek, text(e, id))));
    }

    private static TurnView.Progress progress(RawJsonValue.ObjectValue o) {
        var state = tag(o, "state", TurnView.Progress.State.class);
        return switch (state) {
            case QUEUED, RUNNING -> {
                fields(o, "state", "");
                yield TurnView.Progress.of(state, List.of(), Optional.empty(), Optional.empty());
            }
            case WAITING -> {
                fields(o, "state interactionRefs", "");
                yield TurnView.Progress.of(state, list(o, "interactionRefs", 256, ObservationReader::interactionRef),
                        Optional.empty(), Optional.empty());
            }
            case BLOCKED -> {
                fields(o, "state reasonCode", "");
                yield TurnView.Progress.of(state, List.of(), Optional.of(text(o, "reasonCode")), Optional.empty());
            }
            case TERMINAL -> {
                fields(o, "state termination", "");
                yield TurnView.Progress.of(state, List.of(), Optional.empty(),
                        Optional.of(termination(object(o, "termination"))));
            }
        };
    }

    private static TurnView.Termination termination(RawJsonValue.ObjectValue o) {
        fields(o, "reason at", "code causalCommandRef");
        return TurnView.Termination.of(tag(o, "reason", TurnView.Termination.Reason.class), time(o, "at"),
                optionalText(o, "code"), o
                    .member("causalCommandRef")
                    .map(v -> commandRef(JsonFields.object(v))));
    }

    private static TurnView.Verification verification(RawJsonValue.ObjectValue o) {
        var state = tag(o, "state", TurnView.Verification.State.class);
        return switch (state) {
            case NOT_REQUESTED, PENDING -> {
                fields(o, "state", "");
                yield TurnView.Verification.of(state, Optional.empty(), Optional.empty(), Optional.empty());
            }
            case VERIFIED, FAILED -> {
                fields(o, "state evidenceRef at", "");
                yield TurnView.Verification.of(state, Optional.of(text(o, "evidenceRef")), Optional.of(time(o, "at")),
                        Optional.empty());
            }
            case INCONCLUSIVE -> {
                fields(o, "state reasonCode", "");
                yield TurnView.Verification.of(state, Optional.empty(), Optional.empty(),
                        Optional.of(text(o, "reasonCode")));
            }
        };
    }

    private static TurnView.Delivery delivery(RawJsonValue.ObjectValue o) {
        var state = tag(o, "state", TurnView.Delivery.State.class);
        return switch (state) {
            case NOT_REQUESTED, PENDING -> {
                fields(o, "state", "");
                yield TurnView.Delivery.of(state, Optional.empty(), Optional.empty(), Optional.empty());
            }
            case DELIVERED -> {
                fields(o, "state evidenceRef at", "");
                yield TurnView.Delivery.of(state, Optional.of(text(o, "evidenceRef")), Optional.of(time(o, "at")),
                        Optional.empty());
            }
            case FAILED, UNKNOWN -> {
                fields(o, "state reasonCode", "");
                yield TurnView.Delivery.of(state, Optional.empty(), Optional.empty(), Optional.of(text(o, "reasonCode")));
            }
        };
    }

    private static InteractionView interactionValue(RawJsonValue.ObjectValue o) {
        fields(o, "interactionRef revision preparedCallRef preparedCallViewRef deadline state", "responseCommandRef");
        return InteractionView.of(interactionRef(object(o, "interactionRef")), positive(o, "revision"),
                text(o, "preparedCallRef"), text(o, "preparedCallViewRef"), time(o, "deadline"),
                tag(o, "state", InteractionView.State.class),
                o
                    .member("responseCommandRef")
                    .map(v -> commandRef(JsonFields.object(v))));
    }

    private static SessionSnapshot manifest(RawJsonValue.ObjectValue o) {
        fields(o,
                "apiVersion snapshotRef sessionRef readCut lifecycle configRevision historyHead collections tailCursor expiresAt",
                "");
        version(o);
        RawJsonValue.ObjectValue c = object(o, "collections");
        fields(c, "commands turns interactions", "");
        return SessionSnapshot.of(text(o, "snapshotRef"), session(object(o, "sessionRef")), cut(object(o, "readCut")),
                tag(o, "lifecycle", SessionSnapshot.Lifecycle.class), count(o, "configRevision"),
                count(o, "historyHead"),
                SessionSnapshot.Collections.of(collection(object(c, "commands")), collection(object(c, "turns")),
                        collection(object(c, "interactions"))), text(o, "tailCursor"), time(o, "expiresAt"));
    }

    private static SessionSnapshot.Collection collection(RawJsonValue.ObjectValue o) {
        fields(o, "count firstPageRef", "");
        return SessionSnapshot.Collection.of(count(o, "count"), text(o, "firstPageRef"));
    }

    private static SnapshotPage page(RawJsonValue.ObjectValue o) {
        fields(o, "snapshotRef collection readCut items", "nextPageRef");
        String ref = text(o, "snapshotRef");
        ReadCut cut = cut(object(o, "readCut"));
        Optional<String> next = optionalText(o, "nextPageRef");
        return switch (text(o, "collection")) {
            case "commands" -> SnapshotPage.Commands.of(ref, cut, list(o, "items", 100, ObservationReader::command),
                    next);
            case "turns" -> SnapshotPage.Turns.of(ref, cut, list(o, "items", 100, ObservationReader::turnValue), next);
            case "interactions" -> SnapshotPage.Interactions.of(ref, cut,
                    list(o, "items", 100, ObservationReader::interactionValue), next);
            default -> throw unsupported();
        };
    }

    static OutputRef output(RawJsonValue.ObjectValue o) {
        fields(o, "outputId kind contentRef byteLength mediaType", "");
        return OutputRef.of(text(o, "outputId"), tag(o, "kind", OutputRef.Kind.class), text(o, "contentRef"),
                count(o, "byteLength"), text(o, "mediaType"));
    }

    static EffectObservation effect(RawJsonValue.ObjectValue o) {
        fields(o, "operationRef revision effectKind effectKnowledge dispatchKnowledge evidenceRefs", "");
        RawJsonValue.ObjectValue r = object(o, "operationRef");
        fields(r, "scope operationId", "");
        List<RawJsonValue> raw = JsonFields.array(JsonFields.required(o, "evidenceRefs")).elements();
        if (raw.size() > 64) {
            throw invalid();
        }
        return EffectObservation.of(OperationRef.of(text(r, "scope"), text(r, "operationId")), positive(o, "revision"),
                tag(o, "effectKind", EffectObservation.EffectKind.class),
                tag(o, "effectKnowledge", EffectObservation.EffectKnowledge.class),
                tag(o, "dispatchKnowledge", EffectObservation.DispatchKnowledge.class),
                raw.stream().map(JsonFields::string).toList());
    }

    private static EventPage eventPage(RawJsonValue.ObjectValue o) {
        fields(o, "apiVersion sessionRef viewRef readCut events nextCursor coverage", "");
        version(o);
        RawJsonValue.ObjectValue c = object(o, "coverage");
        fields(c, "kind throughSequence", "");
        constant(c, "kind", "COMPLETE_VISIBLE_PREFIX");
        return EventPage.of(session(object(o, "sessionRef")), text(o, "viewRef"), cut(object(o, "readCut")),
                list(o, "events", 100, ObservationReader::event), text(o, "nextCursor"), count(c, "throughSequence"));
    }

    private static SessionEvent event(RawJsonValue.ObjectValue o) {
        fields(o, "sequence revision kind subject observationRef", "");
        RawJsonValue.ObjectValue s = object(o, "subject");
        var type = tag(s, "type", SessionEvent.Subject.Type.class);
        SessionEvent.Subject subject = switch (type) {
            case COMMAND -> {
                fields(s, "type commandRef", "");
                yield SessionEvent.Subject.of(type, Optional.of(commandRef(object(s, "commandRef"))), Optional.empty(),
                        Optional.empty(), Optional.empty());
            }
            case TURN -> {
                fields(s, "type turnRef", "");
                yield SessionEvent.Subject.of(type, Optional.empty(), Optional.of(turnRef(object(s, "turnRef"))),
                        Optional.empty(), Optional.empty());
            }
            case INTERACTION -> {
                fields(s, "type interactionRef", "");
                yield SessionEvent.Subject.of(type, Optional.empty(), Optional.empty(),
                        Optional.of(interactionRef(object(s, "interactionRef"))), Optional.empty());
            }
            case SESSION -> {
                fields(s, "type sessionRef", "");
                yield SessionEvent.Subject.of(type, Optional.empty(), Optional.empty(), Optional.empty(),
                        Optional.of(session(object(s, "sessionRef"))));
            }
        };
        return SessionEvent.of(positive(o, "sequence"), positive(o, "revision"), tag(o, "kind", SessionEvent.Kind.class),
                subject, text(o, "observationRef"));
    }

    static ReadCut cut(RawJsonValue.ObjectValue o) {
        fields(o, "scope revision viewRef observedAt", "");
        return ReadCut.of(text(o, "scope"), count(o, "revision"), text(o, "viewRef"), time(o, "observedAt"));
    }

    private static SessionRef session(RawJsonValue.ObjectValue o) {
        fields(o, "scope sessionId", "");
        return SessionRef.of(text(o, "scope"), text(o, "sessionId"));
    }

    static TurnRef turnRef(RawJsonValue.ObjectValue o) {
        fields(o, "sessionRef turnId", "");
        return TurnRef.of(session(object(o, "sessionRef")), text(o, "turnId"));
    }

    private static InteractionRef interactionRef(RawJsonValue.ObjectValue o) {
        fields(o, "turnRef interactionId", "");
        return InteractionRef.of(turnRef(object(o, "turnRef")), text(o, "interactionId"));
    }

    private static CommandRef commandRef(RawJsonValue.ObjectValue o) {
        fields(o, "scope commandId", "");
        return CommandRef.of(text(o, "scope"), text(o, "commandId"));
    }

    private static void version(RawJsonValue.ObjectValue o) {
        if (!"1".equals(text(o, "apiVersion"))) {
            throw new ObservationReadException(ObservationReadException.Reason.UNSUPPORTED_API_VERSION);
        }
    }

    private static void constant(RawJsonValue.ObjectValue o, String key, String expected) {
        if (!expected.equals(text(o, key))) {
            throw unsupported();
        }
    }

    private static void fields(RawJsonValue.ObjectValue o, String required, String optional) {
        Set<String> r = names(required), p = names(optional);
        for (String name : o.members().keySet()) {
            if (!r.contains(name) && !p.contains(name)) {
                throw unsupported();
            }
        }
        if (!o.members().keySet().containsAll(r)) {
            throw invalid();
        }
    }

    private static Set<String> names(String names) {
        return names.isEmpty() ? Set.of() : Set.of(names.split(" "));
    }

    private static String text(RawJsonValue.ObjectValue o, String key) {
        return JsonFields.string(JsonFields.required(o, key));
    }

    private static Optional<String> optionalText(RawJsonValue.ObjectValue o, String key) {
        return o.member(key).map(JsonFields::string);
    }

    private static RawJsonValue.ObjectValue object(RawJsonValue.ObjectValue o, String key) {
        return JsonFields.object(JsonFields.required(o, key));
    }

    private static long count(RawJsonValue.ObjectValue o, String key) {
        return JsonFields.wideUInt(JsonFields.required(o, key));
    }

    private static long positive(RawJsonValue.ObjectValue o, String key) {
        return JsonFields.positiveCount(JsonFields.required(o, key));
    }

    private static Instant time(RawJsonValue.ObjectValue o, String key) {
        return JsonFields.microInstant(JsonFields.required(o, key));
    }

    private static <T extends Enum<T>> T tag(RawJsonValue.ObjectValue o, String key, Class<T> type) {
        String value = text(o, key);
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException failure) {
            throw unsupported();
        }
    }

    private static <T> List<T> list(RawJsonValue.ObjectValue o, String key, int max,
            Function<RawJsonValue.ObjectValue, T> read) {
        List<RawJsonValue> values = JsonFields.array(JsonFields.required(o, key)).elements();
        if (values.size() > max) {
            throw invalid();
        }
        return values.stream().map(JsonFields::object).map(read).toList();
    }

    private static RawJsonDocument document(byte[] bytes) {
        try {
            return StrictJsonReader.read(bytes, MAX_BYTES);
        } catch (WireDecodeException failure) {
            throw new ObservationReadException(
                    failure.reason() == WireDecodeException.Reason.BYTE_LIMIT
                    ? ObservationReadException.Reason.BYTE_LIMIT
                    : ObservationReadException.Reason.INVALID_OBSERVATION);
        }
    }

    private static <T> T read(RawJsonDocument document, Function<RawJsonValue.ObjectValue, T> reader) {
        Objects.requireNonNull(document, "document");
        if (document.byteLength() > MAX_BYTES) {
            throw new ObservationReadException(ObservationReadException.Reason.BYTE_LIMIT);
        }
        try {
            return reader.apply(document.root());
        } catch (ObservationReadException failure) {
            throw failure;
        } catch (ProfileReadException failure) {
            throw failure.reason() == ProfileReadException.Reason.UNSUPPORTED_PROFILE
                    ? unsupported()
                    : invalid();
        } catch (ReceiptReadException failure) {
            throw failure.reason() == ReceiptReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS
                    || failure.reason() == ReceiptReadException.Reason.UNSUPPORTED_API_VERSION
                    ? unsupported()
                    : invalid();
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static ObservationReadException invalid() {
        return new ObservationReadException(ObservationReadException.Reason.INVALID_OBSERVATION);
    }

    private static ObservationReadException unsupported() {
        return new ObservationReadException(ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS);
    }
}
