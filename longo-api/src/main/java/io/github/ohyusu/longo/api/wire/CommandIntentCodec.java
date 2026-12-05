package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Approve;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CancelTurn;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CloseNewWork;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateSession;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Decision;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ExactCommittedHead;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.History;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentDelegation;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Reject;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RequestedLimits;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RequiredGuarantee;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Respond;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SealCommands;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SerialCommittedAtStart;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Submit;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SubmitRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.UserInput;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * Pure first-party writer for the complete command intent variants.
 *
 * <p>This is an unstable internal implementation, not a supported extension
 * contract. Successful encoding establishes the typed shape, exact bytes and
 * digest. It does not authenticate actors, authorize targets, validate material
 * provenance, support delegation in a profile, or admit any command.</p>
 */
public final class CommandIntentCodec {
    /**
     * Intent version stored inside the bytes that are hashed.
     */
    public static final String INTENT_VERSION = "cfa.command-intent/1";
    /**
     * Maximum complete canonical envelope size, including all JSON overhead.
     */
    public static final int MAX_INTENT_BYTES = 1_048_576;

    private CommandIntentCodec() {
    }

    /**
     * Encodes the exact explicit request, actor and complete target identity.
     *
     * <p>Optional presence is retained. Only the guarantee set is temporarily
     * sorted; no defaults, current policies, keys or server identities enter the
     * bytes. Embedded bytes remain lazy and resource locators are never opened.
     * This is neither a raw JSON parser nor an authority admission operation.</p>
     *
     * @param input immutable structural input
     * @return canonical UTF-8 bytes and the SHA-256 digest of those same bytes
     */
    public static CanonicalMaterial encode(CommandIntentInput input) {
        Objects.requireNonNull(input, "input");
        preflight(input);
        String kind;
        RestrictedJcs.Value target;
        RestrictedJcs.Value request;
        if(input instanceof CommandIntentInput.ForkSession v){
            kind="FORK_SESSION";target=emptyObject();request=ForkCodec.requestNode(v.request());
        } else if(input instanceof CommandIntentInput.PrepareContext v){
            kind="PREPARE_CONTEXT";target=sessionTarget(v.target());request=ContextWorkCodec.requestNode(v.request());
        } else if(input instanceof CommandIntentInput.CancelContextWork v){
            kind="CANCEL_CONTEXT_WORK";target=sessionTarget(v.target());request=ContextWorkCodec.cancelNode(v.preparation());
        } else if(input instanceof CommandIntentInput.ContributeMemory m){
            kind="CONTRIBUTE_MEMORY";target=sessionTarget(m.target());request=MemoryCodec.requestNode(m.request());
        } else if(input instanceof CommandIntentInput.RevokeMemorySource m){
            kind="REVOKE_MEMORY_SOURCE";target=sessionTarget(m.target());request=MemoryCodec.requestNode(m.request());
        } else if (input instanceof CommandIntentInput.SubmitChild child) {
            kind="SUBMIT_CHILD";target=turnTarget(child.target());request=ChildWorkCodec.requestNode(child.request());
        } else if (input instanceof CommandIntentInput.SettleChildWork child) {
            kind="SETTLE_CHILD_WORK";target=turnTarget(child.target());request=ChildWorkCodec.requestNode(child.request());
        } else if (input instanceof CreateSession create) {
            kind = "CREATE_SESSION";
            target = emptyObject();
            request = createRequest(create.request());
        } else if (input instanceof Submit submit) {
            kind = "SUBMIT";
            target = sessionTarget(submit.target());
            request = submitRequest(submit.request());
        } else if (input instanceof CommandIntentInput.UpdateSession update) {
            kind = "UPDATE_SESSION";
            target = sessionTarget(update.target());
            request = SessionConfigurationCodec.requestNode(update.request());
        } else if (input instanceof CommandIntentInput.PauseTurn pause) {
            kind = "PAUSE_TURN"; target = turnTarget(pause.target()); request = PauseControlCodec.requestNode(pause.request());
        } else if (input instanceof CommandIntentInput.ResumeTurn resume) {
            kind = "RESUME_TURN"; target = turnTarget(resume.target()); request = PauseControlCodec.requestNode(resume.request());
        } else if (input instanceof CancelTurn cancel) {
            kind = "CANCEL_TURN";
            target = turnTarget(cancel.target());
            request = emptyObject();
        } else if (input instanceof Respond respond) {
            kind = "RESPOND";
            target = interactionTarget(respond.target());
            request = RestrictedJcs.object(Map.of("expectedRevision", count(respond.request().expectedRevision()),
                    "decision", decision(respond.request().decision())));
        } else if (input instanceof CloseNewWork close) {
            kind = "CLOSE_NEW_WORK";
            target = sessionTarget(close.target());
            request = emptyObject();
        } else if (input instanceof SealCommands seal) {
            kind = "SEAL_COMMANDS";
            target = sessionTarget(seal.target());
            request = emptyObject();
        } else {
            throw new IllegalArgumentException("unsupported command intent kind");
        }
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("intentVersion", RestrictedJcs.string(INTENT_VERSION));
        fields.put("scope", RestrictedJcs.string(scope(input)));
        fields.put("kind", RestrictedJcs.string(kind));
        fields.put("target", target);
        fields.put("actor", actor(input.actor()));
        fields.put("request", request);
        input
            .delegation()
            .ifPresent(value -> fields.put("delegation", delegation(value)));
        return new CanonicalMaterial(RestrictedJcs.encode(RestrictedJcs.object(fields), MAX_INTENT_BYTES));
    }

    /**
     * Encodes the exact UserInput subtree used by a SUBMIT intent.
     *
     * <p>The byte length is the input admission metric: UTF-8 JCS of the input,
     * including explicitly present metadata, without actor, target, history or
     * envelope fields. Metadata absence and an empty metadata object remain
     * distinct. The existing intent structural byte bound applies; a Session's
     * smaller per-command and retained-input budgets are enforced by admission.
     * The complete command intent still has its own total byte bound.</p>
     *
     * <p>The result carries bytes and their digest only. This subtree has no
     * independent material schema and does not establish admission or authority.</p>
     *
     * @param input immutable structural input
     * @return exact canonical input bytes and the SHA-256 digest of those bytes
     */
    public static CanonicalMaterial encodeUserInput(UserInput input) {
        Objects.requireNonNull(input, "input");
        includeUserInput(new ContentNodes.Budget(MAX_INTENT_BYTES), input);
        return new CanonicalMaterial(RestrictedJcs.encode(userInput(input), MAX_INTENT_BYTES));
    }

    /**
     * Writes the request body consumed by the selected command reader, using the
     * same subtree as the intent writer. Route, actor and key are supplied separately.
     * @param input exact typed command input
     * @return canonical request bytes, not an intent fingerprint
     */
    public static CanonicalMaterial encodeRequest(CommandIntentInput input) {
        Objects.requireNonNull(input, "input");
        preflight(input);
        RestrictedJcs.Value request;
        if(input instanceof CommandIntentInput.ForkSession v){request=ForkCodec.requestNode(v.request());
        } else if(input instanceof CommandIntentInput.PrepareContext v){request=ContextWorkCodec.requestNode(v.request());
        } else if(input instanceof CommandIntentInput.CancelContextWork v){request=ContextWorkCodec.cancelNode(v.preparation());
        } else if(input instanceof CommandIntentInput.ContributeMemory m){request=MemoryCodec.requestNode(m.request());
        } else if(input instanceof CommandIntentInput.RevokeMemorySource m){request=MemoryCodec.requestNode(m.request());
        } else if (input instanceof CommandIntentInput.SubmitChild child) {
            request=ChildWorkCodec.requestNode(child.request());
        } else if (input instanceof CommandIntentInput.SettleChildWork child) {
            request=ChildWorkCodec.requestNode(child.request());
        } else if (input instanceof CreateSession create) {
            request = createRequest(create.request());
        } else if (input instanceof Submit submit) {
            request = submitRequest(submit.request());
        } else if (input instanceof CommandIntentInput.PauseTurn pause) {
            request = PauseControlCodec.requestNode(pause.request());
        } else if (input instanceof CommandIntentInput.ResumeTurn resume) {
            request = PauseControlCodec.requestNode(resume.request());
        } else if (input instanceof CommandIntentInput.UpdateSession update) {
            request = SessionConfigurationCodec.requestNode(update.request());
        } else if (input instanceof Respond respond) {
            request = RestrictedJcs.object(Map.of("expectedRevision", count(respond.request().expectedRevision()),
                    "decision", decision(respond.request().decision())));
        } else {
            request = emptyObject();
        }
        return new CanonicalMaterial(RestrictedJcs.encode(request, MAX_INTENT_BYTES));
    }

    private static String scope(CommandIntentInput input) {
        if(input instanceof CommandIntentInput.ForkSession v)return v.parentScope();
        if(input instanceof CommandIntentInput.PrepareContext v)return v.target().scope();
        if(input instanceof CommandIntentInput.CancelContextWork v)return v.target().scope();
        if(input instanceof CommandIntentInput.ContributeMemory m)return m.target().scope();
        if(input instanceof CommandIntentInput.RevokeMemorySource m)return m.target().scope();
        if (input instanceof CommandIntentInput.SubmitChild child) return child.target().sessionRef().scope();
        if (input instanceof CommandIntentInput.SettleChildWork child) return child.target().sessionRef().scope();
        if (input instanceof CreateSession create) {
            return create.parentScope();
        } else if (input instanceof Submit submit) {
            return submit.target().scope();
        } else if (input instanceof CommandIntentInput.UpdateSession update) {
            return update.target().scope();
        } else if (input instanceof CommandIntentInput.PauseTurn pause) {
            return pause.target().sessionRef().scope();
        } else if (input instanceof CommandIntentInput.ResumeTurn resume) {
            return resume.target().sessionRef().scope();
        } else if (input instanceof CancelTurn cancel) {
            return cancel.target().sessionRef().scope();
        } else if (input instanceof Respond respond) {
            return respond.target().turnRef().sessionRef().scope();
        } else if (input instanceof CloseNewWork close) {
            return close.target().scope();
        } else if (input instanceof SealCommands seal) {
            return seal.target().scope();
        }
        throw new IllegalArgumentException("unsupported command intent kind");
    }

    private static void preflight(CommandIntentInput input) {
        ContentNodes.Budget budget = new ContentNodes.Budget(MAX_INTENT_BYTES);
        budget.include(scope(input));
        budget.include(input.actor().issuerId());
        budget.include(input.actor().subjectId());
        budget.include(input.actor().kind().name());
        input.delegation().ifPresent(value -> {
            budget.include(value.issuerId());
            budget.include(value.grantId());
            budget.include(Long.toString(value.grantRevision()));
            budget.include(value.grantMaterialRef());
        });
        if(input instanceof CommandIntentInput.ForkSession v){budget.include(v.request().source().scope());budget.include(v.request().source().sessionId());preflight(new CreateSession(v.parentScope(),v.actor(),ForkCodec.creation(v.request().target()),v.delegation()));
        } else if(input instanceof CommandIntentInput.PrepareContext v){includeTurn(budget,v.request().originTurn());budget.include(v.request().policyId());if(v.request() instanceof ContextPreparationRequest.Retrieval x)budget.include(x.query());
        } else if(input instanceof CommandIntentInput.CancelContextWork v){budget.include(v.target().scope());budget.include(v.target().sessionId());budget.include(v.preparation().commandId());
        } else if(input instanceof CommandIntentInput.ContributeMemory m){budget.include(m.target().scope());budget.include(m.target().sessionId());budget.include(m.request().text());
        } else if(input instanceof CommandIntentInput.RevokeMemorySource m){budget.include(m.target().scope());budget.include(m.target().sessionId());
        } else if (input instanceof CommandIntentInput.SubmitChild child) {
            includeTurn(budget,child.target());
            includeUserInput(budget,new UserInput(child.request().submission().content(),child.request().submission().metadata()));
        } else if (input instanceof CommandIntentInput.SettleChildWork child) {
            includeTurn(budget,child.target());
            for(var item:child.request().items()){budget.include(item.workCommand().scope());budget.include(item.workCommand().commandId());budget.include(item.reasonCode());item.deliveryRef().ifPresent(budget::include);}
        } else if (input instanceof CreateSession create) {
            CreateRequest request = create.request();
            request.releaseRef().ifPresent(budget::include);
            request
                .requiredGuarantees()
                .ifPresent(values -> values.forEach(value -> {
                    budget.include(value.id());
                    budget.include(Long.toString(value.version()));
                }));
            request.requestedLimits().ifPresent(value -> {
                includeCount(budget, value.maxAcceptedTurns());
                includeCount(budget, value.maxQueuedTurns());
                includeCount(budget, value.maxInputBytesPerCommand());
            });
        } else if (input instanceof Submit submit) {
            budget.include(submit.target().sessionId());
            SubmitRequest request = submit.request();
            includeUserInput(budget, request.input());
            request.history().ifPresent(history -> {
                if (history instanceof ExactCommittedHead exact) {
                    budget.include(Long.toString(exact.head()));
                }
            });
            includeCount(budget, request.expectedConfigRevision());
            request
                .deadline()
                .ifPresent(value -> budget.include(WireScalars.microInstant(value)));
        } else if (input instanceof CommandIntentInput.PauseTurn pause) {
            includeTurn(budget, pause.target()); budget.include(pause.request().reason());
        } else if (input instanceof CommandIntentInput.ResumeTurn resume) {
            includeTurn(budget, resume.target()); includeTurn(budget, resume.request().causeRef().turnRef());
            budget.include(resume.request().causeRef().pauseCommandRef().scope());
            budget.include(resume.request().causeRef().pauseCommandRef().commandId());
        } else if (input instanceof CancelTurn cancel) {
            includeTurn(budget, cancel.target());
        } else if (input instanceof Respond respond) {
            includeTurn(budget, respond.target().turnRef());
            budget.include(respond.target().interactionId());
            budget.include(Long.toString(respond.request().expectedRevision()));
            Decision value = respond.request().decision();
            if (value instanceof Approve approve) {
                budget.include(approve.preparedCallRef());
            } else if (value instanceof Reject reject) {
                budget.include(reject.reasonCode());
            }
        } else if (input instanceof CloseNewWork close) {
            budget.include(close.target().sessionId());
        } else if (input instanceof SealCommands seal) {
            budget.include(seal.target().sessionId());
        }
    }

    private static void includeUserInput(ContentNodes.Budget budget, UserInput input) {
        ContentNodes.includeMessageContent(budget, input.content());
        input
            .metadata()
            .ifPresent(values -> values.forEach((key, value) -> {
                budget.include(key);
                budget.include(value);
            }));
    }

    private static void includeTurn(ContentNodes.Budget budget, TurnRef target) {
        budget.include(target.sessionRef().sessionId());
        budget.include(target.turnId());
    }

    private static void includeCount(ContentNodes.Budget budget, OptionalLong value) {
        value.ifPresent(count -> budget.include(Long.toString(count)));
    }

    private static RestrictedJcs.Value actor(IntentActor value) {
        return RestrictedJcs.object(Map.of("issuerId", RestrictedJcs.string(value.issuerId()), "subjectId",
                RestrictedJcs.string(value.subjectId()), "kind", RestrictedJcs.string(value.kind().name())));
    }

    private static RestrictedJcs.Value delegation(IntentDelegation value) {
        return RestrictedJcs.object(Map.of("issuerId", RestrictedJcs.string(value.issuerId()), "grantId",
                RestrictedJcs.string(value.grantId()), "grantRevision", count(value.grantRevision()), "grantMaterialRef",
                RestrictedJcs.string(value.grantMaterialRef())));
    }

    private static RestrictedJcs.Value sessionTarget(SessionRef target) {
        return RestrictedJcs.object(Map.of("sessionId", RestrictedJcs.string(target.sessionId())));
    }

    private static RestrictedJcs.Value turnTarget(TurnRef target) {
        return RestrictedJcs.object(Map.of("sessionId", RestrictedJcs.string(target.sessionRef().sessionId()), "turnId",
                RestrictedJcs.string(target.turnId())));
    }

    private static RestrictedJcs.Value interactionTarget(InteractionRef target) {
        return RestrictedJcs.object(Map.of("sessionId", RestrictedJcs.string(target
                    .turnRef()
                    .sessionRef()
                    .sessionId()), "turnId", RestrictedJcs.string(target.turnRef().turnId()), "interactionId",
                RestrictedJcs.string(target.interactionId())));
    }

    static RestrictedJcs.Value createRequest(CreateRequest request) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        request
            .releaseRef()
            .ifPresent(value -> fields.put("releaseRef", RestrictedJcs.string(value)));
        request.requiredGuarantees().ifPresent(values -> {
            List<RequiredGuarantee> sorted = new ArrayList<>(values);
            sorted.sort(Comparator.comparing(RequiredGuarantee::id));
            List<RestrictedJcs.Value> nodes = new ArrayList<>(sorted.size());
            for (RequiredGuarantee value : sorted) {
                nodes.add(RestrictedJcs.object(Map.of("id", RestrictedJcs.string(value.id()), "version",
                        count(value.version()))));
            }
            fields.put("requiredGuarantees", RestrictedJcs.array(nodes));
        });
        request
            .requestedLimits()
            .ifPresent(value -> fields.put("requestedLimits", limits(value)));
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value limits(RequestedLimits value) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        putCount(fields, "maxAcceptedTurns", value.maxAcceptedTurns());
        putCount(fields, "maxQueuedTurns", value.maxQueuedTurns());
        putCount(fields, "maxInputBytesPerCommand", value.maxInputBytesPerCommand());
        return RestrictedJcs.object(fields);
    }

    static RestrictedJcs.Value submitRequest(SubmitRequest request) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("input", userInput(request.input()));
        request.memory().ifPresent(v->fields.put("memoryUse",MemoryCodec.node(MemoryCodec.use(v))));
        request.context().ifPresent(v->fields.put("contextUse",ContextWorkCodec.node(ContextWorkCodec.use(v))));
        request
            .history()
            .ifPresent(value -> fields.put("history", history(value)));
        putCount(fields, "expectedConfigRevision", request.expectedConfigRevision());
        request
            .deadline()
            .ifPresent(value -> fields.put("deadline", RestrictedJcs.string(WireScalars.microInstant(value))));
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value userInput(UserInput input) {
        Map<String, RestrictedJcs.Value> fields = new LinkedHashMap<>();
        fields.put("content", ContentNodes.messageContent(input.content()));
        input.metadata().ifPresent(values -> {
            Map<String, RestrictedJcs.Value> entries = new LinkedHashMap<>();
            values.forEach((key, value) -> {
                WireScalars.unicode(key, "metadata key", 64);
                if (key.isEmpty()) {
                    throw new IllegalArgumentException("metadata key must not be empty");
                }
                entries.put(key, RestrictedJcs.string(WireScalars.unicode(value, "metadata value", 4_096)));
            });
            fields.put("metadata", RestrictedJcs.object(entries));
        });
        return RestrictedJcs.object(fields);
    }

    private static RestrictedJcs.Value history(History value) {
        if (value instanceof SerialCommittedAtStart) {
            return RestrictedJcs.object(Map.of("mode", RestrictedJcs.string("SERIAL_COMMITTED_AT_START")));
        } else if (value instanceof ExactCommittedHead exact) {
            return RestrictedJcs.object(Map.of("mode", RestrictedJcs.string("EXACT_COMMITTED_HEAD"), "head",
                    count(exact.head())));
        }
        throw new IllegalArgumentException("unsupported history mode");
    }

    private static RestrictedJcs.Value decision(Decision value) {
        if (value instanceof Approve approve) {
            return RestrictedJcs.object(Map.of("kind", RestrictedJcs.string("APPROVE"), "preparedCallRef",
                    RestrictedJcs.string(approve.preparedCallRef())));
        } else if (value instanceof Reject reject) {
            return RestrictedJcs.object(Map.of("kind", RestrictedJcs.string("REJECT"), "reasonCode",
                    RestrictedJcs.string(reject.reasonCode())));
        }
        throw new IllegalArgumentException("unsupported response decision");
    }

    private static void putCount(Map<String, RestrictedJcs.Value> fields, String name, OptionalLong value) {
        value.ifPresent(count -> fields.put(name, count(count)));
    }

    private static RestrictedJcs.Value count(long value) {
        return RestrictedJcs.string(Long.toString(value));
    }

    private static RestrictedJcs.Value emptyObject() {
        return RestrictedJcs.object(Map.of());
    }
}
