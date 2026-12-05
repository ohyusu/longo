package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.http.SessionPrincipal.Permission;
import io.github.ohyusu.longo.http.SessionEndpoint.*;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.CommandReadException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exact HTTP projection of the actual same-domain authority; no acceptance or execution state is inferred.
 */
final class ManagedEndpoint {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ManagedEndpoint() {
    }

    static Permission permission(Operation operation) {
        return switch (operation) {
            case CREATE_SESSION -> Permission.CREATE_SESSION;
            case FORK_SESSION -> Permission.FORK_SESSION;
            case SUBMIT -> Permission.SUBMIT;
            case PREPARE_CONTEXT -> Permission.PREPARE_CONTEXT;
            case CANCEL_CONTEXT_WORK -> Permission.CANCEL_CONTEXT_WORK;
            case CONTRIBUTE_MEMORY -> Permission.CONTRIBUTE_MEMORY;
            case REVOKE_MEMORY_SOURCE -> Permission.REVOKE_MEMORY_SOURCE;
            case SUBMIT_CHILD -> Permission.SUBMIT_CHILD;
            case SETTLE_CHILD_WORK -> Permission.SETTLE_CHILD_WORK;
            case UPDATE_SESSION -> Permission.UPDATE_SESSION;
            case CANCEL_TURN -> Permission.CANCEL_TURN;
            case PAUSE_TURN -> Permission.PAUSE_TURN;
            case RESUME_TURN -> Permission.RESUME_TURN;
            case RESPOND -> Permission.RESPOND;
            case CLOSE_NEW_WORK -> Permission.CLOSE_NEW_WORK;
            case SEAL_COMMANDS -> Permission.SEAL_COMMANDS;
            default -> Permission.READ;
        };
    }

    static Response handle(PostgresSessionAuthority authority, TrustedOwner owner, TrustedInteractionActor approver,
            Request request, ManagedModelProgress progress) {
        try {
            return switch (request.operation()) {
                case CHILD_WORK -> new Response(200, SessionObservationCodec.encode(authority.childWork(owner,
                        session(request), CommandRef.of(request.scope().orElseThrow(), request.childCommandId().orElseThrow()))).bytes());
                case CREATION_SCOPE -> parent(authority.creationScope(owner));
                case CREATION_COMMAND -> lookup(authority.lookup(owner, request.scope().orElseThrow(),
                        request.key().orElseThrow()));
                case COMMAND -> lookup(commandLookup(authority, owner, approver, request));
                case CREATE_SESSION, FORK_SESSION, SUBMIT, UPDATE_SESSION, PREPARE_CONTEXT, CANCEL_CONTEXT_WORK, CONTRIBUTE_MEMORY, REVOKE_MEMORY_SOURCE, SUBMIT_CHILD, SETTLE_CHILD_WORK, CANCEL_TURN, PAUSE_TURN, RESUME_TURN, RESPOND, CLOSE_NEW_WORK, SEAL_COMMANDS -> {
                    // Serialization is outside the authority call's known rejection catch below.
                    CommandReceipt receipt = admit(authority, owner, approver, request);
                    yield new Response(202, CommandReceiptCodec.encodeAccepted(receipt).bytes());
                }
                case MEMORY -> new Response(200, SessionObservationCodec.encode(
                        authority.memory(owner, session(request))).bytes());
                case CONTEXT_STATE -> new Response(200, SessionObservationCodec.encode(
                        authority.contextState(owner, session(request))).bytes());
                case CONTEXT_WORK -> new Response(200, SessionObservationCodec.encode(
                        authority.contextWork(owner, session(request), CommandRef.of(request.scope().orElseThrow(),
                                request.contextCommandId().orElseThrow()))).bytes());
                case TURN -> turn(authority.turn(owner, target(request)));
                case MODEL_PROGRESS -> {
                    var original = authority.turn(owner, target(request));
                    Optional<io.github.ohyusu.longo.api.session.ModelProgressResponse.Preview> preview = Optional.empty();
                    if (original.binding().isPresent() && authority.canDiscloseTurnContents(owner, original.ref())) {
                        preview = progress.snapshot(original.binding().orElseThrow().executionId());
                        // A concurrent resource revocation must hide a prefix already present in memory.
                        if (preview.isPresent() && !authority.canDiscloseTurnContents(owner, original.ref())) preview = Optional.empty();
                    }
                    owner.require(TrustedOwner.Action.READ);
                    yield new Response(200, SessionObservationCodec.encode(
                            new io.github.ohyusu.longo.api.session.ModelProgressResponse(original.ref(), preview)).bytes());
                }
                case PAUSE_STATE -> new Response(200, SessionObservationCodec.encode(
                        authority.pauseState(owner, target(request))).bytes());
                case INTERACTION -> new Response(200,
                        authority.interaction(approver,
                                InteractionRef.of(target(request), request.interactionId().orElseThrow())).bytes());
                case OUTPUTS -> outputs(authority.outputs(owner, target(request), Optional.of(cursor(request))));
                case MATERIAL -> new Response(200, material(authority, owner, approver, request).bytes());
                case EFFECTS -> effects(authority.effects(owner, target(request), Optional.of(cursor(request))));
                case CONFIGURATION -> new Response(200, SessionObservationCodec.encode(
                        authority.configuration(owner, session(request))).bytes());
                case SNAPSHOT -> new Response(200, authority.snapshot(owner, session(request)).bytes());
                case SNAPSHOT_PAGE -> new Response(200,
                        authority
                            .snapshotPage(owner, session(request), request.snapshotId().orElseThrow(),
                                    request.pageId().orElseThrow())
                            .bytes());
                case EVENTS -> new Response(200, authority.events(owner, session(request), cursor(request)).bytes());
            };
        } catch (KnownRejection rejected) {
            return rejected.response;
        } catch (SessionAuthorityException failure) {
            return authorityFailure(failure.reason(), request.operation());
        }
    }

    private static CommandLookup commandLookup(PostgresSessionAuthority authority, TrustedOwner owner,
            TrustedInteractionActor approver, Request request) {
        try {
            return authority.lookup(owner, session(request), request.key().orElseThrow());
        } catch (SessionAuthorityException failure) {
            if (!canTryInteraction(failure)) {
                throw failure;
            }
            return authority.lookupResponse(approver, session(request), request.key().orElseThrow());
        }
    }

    private static MaterialView material(PostgresSessionAuthority authority, TrustedOwner owner,
            TrustedInteractionActor approver, Request request) {
        try {
            return authority.material(owner, request.scope().orElseThrow(), request.materialRef().orElseThrow());
        } catch (SessionAuthorityException failure) {
            if (!canTryInteraction(failure)) {
                throw failure;
            }
            return authority.interactionMaterial(approver, request.scope().orElseThrow(),
                    request.materialRef().orElseThrow());
        }
    }

    private static boolean canTryInteraction(SessionAuthorityException failure) {
        return failure.reason() == SessionAuthorityException.Reason.UNAUTHORIZED
                || failure.reason() == SessionAuthorityException.Reason.NOT_FOUND;
    }

    private static CommandReceipt admit(PostgresSessionAuthority authority, TrustedOwner owner,
            TrustedInteractionActor approver, Request request) {
        CommandReadContext context = switch (request.operation()) {
            case FORK_SESSION -> new CommandReadContext.Fork(request.scope().orElseThrow(), owner.actor(), Optional.empty());
            case CREATE_SESSION -> new CommandReadContext.Create(request.scope().orElseThrow(), owner.actor(),
                    Optional.empty());
            case PREPARE_CONTEXT -> new CommandReadContext.PrepareContext(session(request), owner.actor(), Optional.empty());
            case CANCEL_CONTEXT_WORK -> new CommandReadContext.CancelContextWork(session(request), owner.actor(), Optional.empty());
            case CONTRIBUTE_MEMORY -> new CommandReadContext.ContributeMemory(session(request), owner.actor(), Optional.empty());
            case REVOKE_MEMORY_SOURCE -> new CommandReadContext.RevokeMemorySource(session(request), owner.actor(), Optional.empty());
            case SUBMIT_CHILD -> new CommandReadContext.SubmitChild(target(request), owner.actor(), Optional.empty());
            case SETTLE_CHILD_WORK -> new CommandReadContext.SettleChildWork(target(request), owner.actor(), Optional.empty());
            case UPDATE_SESSION -> new CommandReadContext.UpdateSession(session(request), owner.actor(), Optional.empty());
            case SUBMIT -> new CommandReadContext.Submit(session(request), owner.actor(), Optional.empty());
            case CANCEL_TURN -> new CommandReadContext.Cancel(target(request), owner.actor(), Optional.empty());
            case PAUSE_TURN -> new CommandReadContext.PauseTurn(target(request), owner.actor(), Optional.empty());
            case RESUME_TURN -> new CommandReadContext.ResumeTurn(target(request), owner.actor(), Optional.empty());
            case RESPOND -> new CommandReadContext.Respond(InteractionRef.of(target(request),
                            request.interactionId().orElseThrow()), approver.actor(), Optional.empty());
            case CLOSE_NEW_WORK -> new CommandReadContext.CloseNewWork(session(request), owner.actor(), Optional.empty());
            case SEAL_COMMANDS -> new CommandReadContext.SealCommands(session(request), owner.actor(), Optional.empty());
            default -> throw new IllegalStateException("Not a command operation");
        };
        try {
            if (context instanceof CommandReadContext.Respond respond) {
                return authority.respond(approver, request.key().orElseThrow(), request.body().orElseThrow(), respond);
            }
            return authority.command(owner, request.key().orElseThrow(), request.body().orElseThrow(), context);
        } catch (CommandReadException invalid) {
            Response response = switch (invalid.reason()) {
                case INTENT_VERSION_UNAVAILABLE -> error(503, "INTENT_VERSION_UNAVAILABLE", "MATCH", "UNDETERMINED");
                case REQUEST_TOO_LARGE -> error(413, "REQUEST_TOO_LARGE", "DECODE", "NOT_ACCEPTED_THIS_ATTEMPT");
                case INVALID_REQUEST -> error(400, "INVALID_REQUEST", "DECODE", "NOT_ACCEPTED_THIS_ATTEMPT");
                case CONTENT_REPRESENTATION_UNAVAILABLE -> error(422, "REQUIRED_GUARANTEE_UNSUPPORTED", "ADMIT",
                        "NOT_ACCEPTED_THIS_ATTEMPT");
                case INTENT_NORMALIZATION_FAILED -> error(503, "INTERNAL_ERROR", "UNKNOWN", "UNDETERMINED");
            };
            throw new KnownRejection(response);
        }
    }

    private static SessionRef session(Request request) {
        return SessionRef.of(request.scope().orElseThrow(), request.sessionId().orElseThrow());
    }

    private static TurnRef target(Request request) {
        return TurnRef.of(session(request), request.turnId().orElseThrow());
    }

    private static String cursor(Request request) {
        return optionalCursor(request)
            .orElseThrow(() -> new KnownRejection(error(400, "INVALID_CURSOR", "OBSERVE", "UNDETERMINED")));
    }

    private static Optional<String> optionalCursor(Request request) {
        if (request.query().isEmpty()) {
            return Optional.empty();
        }
        String query = request.query().orElseThrow();
        if (!query.startsWith("cursor=") || query.indexOf('&') >= 0) {
            throw new KnownRejection(error(400, "INVALID_CURSOR", "OBSERVE", "UNDETERMINED"));
        }
        try {
            return Optional.of(WireScalars.opaqueRef(query.substring(7), "cursor"));
        } catch (IllegalArgumentException invalid) {
            throw new KnownRejection(error(400, "INVALID_CURSOR", "OBSERVE", "UNDETERMINED"));
        }
    }

    private static Response parent(ParentView view) {
        var offers = view
            .offers()
            .stream()
            .map(offer -> Map.of("id", offer.id(), "capabilities", offer.capabilities().stream().map(Enum::name).toList(), "guarantees",
                    offer
                        .guarantees()
                        .stream()
                        .map(g -> Map.of("id", g.id(), "version", count(g.version())))
                        .toList()))
            .toList();
        return json(Map.of("apiVersion", "1", "scope", view.scope(), "readCut", cut(view.readCut()), "coverage",
                coverage(view.coverage(), view.revision()), "supportedProfiles", offers));
    }

    private static Response lookup(CommandLookup view) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("apiVersion", "1");
        result.put("scope", view.scope());
        result.put("readCut", cut(view.readCut()));
        result.put("coverage", coverage(view.coverage(), view.revision()));
        result.put("status", view.receipt().isPresent() ? "FOUND" : "ABSENT_AT_READ");
        view.receipt().ifPresent(receipt -> {
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("receipt", JSON.readTree(CommandReceiptCodec.encode(receipt).bytes()));
            view
                .control()
                .ifPresent(control -> command.put("control", control(receipt, control)));
            result.put("commandView", command);
        });
        return json(result);
    }

    private static Object control(CommandReceipt receipt, ControlView view) {
        return SessionViewCodec.control(receipt, view);
    }

    private static Response turn(TurnView view) {
        return json(Map.of("apiVersion", "1", "readCut", SessionViewCodec.cut(view.readCut()), "turn",
                SessionViewCodec.turnValue(view)));
    }

    private static Response outputs(OutputPage page) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("apiVersion", "1");
        result.put("collectionRef", page.collectionRef());
        result.put("readCut", cut(page.readCut()));
        result.put("items",
                page
                    .items()
                    .stream()
                    .map(item -> Map.of("outputId", item.outputId(), "kind", item.kind(), "contentRef",
                            item.contentRef(), "byteLength", count(item.byteLength()), "mediaType", item.mediaType()))
                    .toList());
        page
            .nextPageRef()
            .ifPresent(value -> result.put("nextPageRef", value));
        return json(result);
    }

    private static Response effects(EffectPage page) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("apiVersion", "1");
        result.put("collectionRef", page.collectionRef());
        result.put("readCut", cut(page.readCut()));
        result.put("items", page.items());
        page
            .nextPageRef()
            .ifPresent(value -> result.put("nextPageRef", value));
        return json(result);
    }

    private static Object cut(ReadCut cut) {
        return Map.of("scope", cut.scope(), "revision", count(cut.revision()), "viewRef", cut.viewRef(), "observedAt",
                WireScalars.microInstant(cut.observedAt()));
    }

    private static Object coverage(String coverage, long revision) {
        if (!"FULL".equals(coverage)) {
            throw new IllegalStateException("Receipt coverage is unavailable");
        }
        return Map.of("kind", "COMPLETE_FOR_SCOPE", "throughRevision", count(revision));
    }

    private static Object ref(SessionRef ref) {
        return Map.of("scope", ref.scope(), "sessionId", ref.sessionId());
    }

    private static Object ref(TurnRef ref) {
        return Map.of("sessionRef", ref(ref.sessionRef()), "turnId", ref.turnId());
    }

    private static Object ref(CommandRef ref) {
        return Map.of("scope", ref.scope(), "commandId", ref.commandId());
    }

    private static String count(long value) {
        return Long.toString(value);
    }

    private static Response json(Object value) {
        return new Response(200, JSON.writeValueAsBytes(value));
    }

    static Response forbidden() {
        return error(403, "FORBIDDEN", "AUTHORIZE", "UNDISCLOSED");
    }

    static Response notFound() {
        return error(404, "NOT_FOUND", "RESOLVE", "UNDISCLOSED");
    }

    static Response unavailableBeforeInvocation(boolean read) {
        return read
                ? error(503, "OBSERVATION_UNAVAILABLE", "OBSERVE", "UNDETERMINED")
                : error(503, "SERVICE_UNAVAILABLE", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
    }

    private static Response authorityFailure(SessionAuthorityException.Reason reason, Operation operation) {
        return switch (reason) {
            case UNAUTHORIZED -> forbidden();
            case NOT_FOUND -> notFound();
            case INTENT_CONFLICT -> error(409, "COMMAND_CONFLICT", "MATCH", "KEY_OCCUPIED_BY_OTHER_INTENT");
            case NEW_WORK_CLOSED -> error(409,
                    operation == Operation.CLOSE_NEW_WORK ? "ALREADY_NEW_WORK_CLOSED" : "SESSION_NEW_WORK_CLOSED",
                    "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
            case COMMANDS_SEALED -> error(409,
                    operation == Operation.SEAL_COMMANDS ? "ALREADY_SEALED" : "SESSION_SEALED", "ADMIT",
                    "NOT_ACCEPTED_THIS_ATTEMPT");
            case CAPACITY_EXCEEDED -> error(429, "COMMAND_CAPACITY", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
            case RELEASE_UNAVAILABLE, MEMORY_PROVENANCE_UNAVAILABLE -> error(422, "MATERIAL_UNAVAILABLE", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
            case PROFILE_UNAVAILABLE, REQUIRED_GUARANTEE_UNAVAILABLE -> error(422, "REQUIRED_GUARANTEE_UNSUPPORTED",
                    "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
            case UNSUPPORTED -> permission(operation) == Permission.READ
                    ? error(422, "OBSERVATION_UNAVAILABLE", "OBSERVE", "UNDETERMINED")
                    : error(422, "REQUIRED_GUARANTEE_UNSUPPORTED", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
            case CHILD_WORK_REVISION_CONFLICT, CHILD_WORK_COVERAGE_MISMATCH, CHILD_DELIVERY_CHANGED, MEMORY_REVISION_CONFLICT, MEMORY_SOURCE_INVALIDATED, MEMORY_SCOPE_CLOSED, INVALID_HISTORY_HEAD, DEADLINE_EXCEEDED, CONFIG_REVISION_CONFLICT, CONFIGURATION_LIMIT_EXCEEDED, RELEASE_NOT_ADMITTED, NOT_QUIESCENT -> error(409,
                    "PRECONDITION_FAILED", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
            case TARGET_TERMINAL -> error(409, "TARGET_TERMINAL", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
            case ALREADY_RELEASED -> error(409, "ALREADY_RELEASED", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
            case OBSERVATION_UNAVAILABLE -> error(503, "OBSERVATION_UNAVAILABLE", "OBSERVE", "UNDETERMINED");
            case INTERACTION_ALREADY_DECIDED, INTERACTION_REVISION_CONFLICT, INTERACTION_PREPARED_CALL_MISMATCH -> error(409,
                    reason.name(), "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
            case INTEGRITY_FAILURE, STORE_UNAVAILABLE -> error(503, "INTERNAL_ERROR", "UNKNOWN", "UNDETERMINED");
            case VIEW_CHANGED, CURSOR_GAP -> error(409, reason.name(), "OBSERVE", "UNDETERMINED");
            case SNAPSHOT_EXPIRED, CURSOR_EXPIRED -> error(410, reason.name(), "OBSERVE", "UNDETERMINED");
            case INVALID_CURSOR -> error(400, reason.name(), "OBSERVE", "UNDETERMINED");
            case OBSERVATION_CAPACITY -> error(503, reason.name(), "OBSERVE", "UNDETERMINED");
            case OUTCOME_UNKNOWN -> error(503, "ADMISSION_UNCONFIRMED", "COMMIT", "UNDETERMINED");
        };
    }

    private static Response error(int status, String code, String phase, String knowledge) {
        return new Response(status,
                JSON.writeValueAsBytes(Map.of("apiVersion", "1", "reply", "error", "error",
                        Map.of("code", code, "phase", phase, "admissionKnowledge", knowledge, "recovery", List.of()))));
    }

    private static final class KnownRejection extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final Response response;

        private KnownRejection(Response response) {
            super("Request rejected", null, false, false);
            this.response = response;
        }
    }
}
