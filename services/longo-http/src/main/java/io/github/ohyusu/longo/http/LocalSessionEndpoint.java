package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.session.LocalSessionAccess;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.CommandReadException;
import io.github.ohyusu.longo.protocol.decode.SelectedCommandReader;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.Predicate;

/**
 * Borrowed version-one HTTP projection of one Local authority in one explicitly bound domain.
 * This adapter stores no sessions, command keys, materials, cursors, or execution state.
 * @hidden
 */
public final class LocalSessionEndpoint implements SessionEndpoint {
    private final HarnessAgent agent;
    private final String tenant;
    private final String application;

    /**
     * Binds a borrowed agent to the domain supplied by its trusted HTTP authenticator.
     * @param agent existing Local authority, owned and closed by the application
     * @param tenant exact trusted tenant routing identity
     * @param application exact trusted application routing identity
     */
    public LocalSessionEndpoint(HarnessAgent agent, String tenant, String application) {
        this.agent = Objects.requireNonNull(agent, "agent");
        this.tenant = WireScalars.opaqueRef(tenant, "tenant");
        this.application = WireScalars.opaqueRef(application, "application");
        agent.bindSessionDomain(this.tenant, this.application);
    }

    @Override
    public Response handle(SessionPrincipal principal, Request request,
            Predicate<SessionPrincipal.Permission> currentAuthority) {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(currentAuthority, "currentAuthority");
        if (!tenant.equals(principal.tenant()) || !application.equals(principal.application())) {
            return error(404, "NOT_FOUND", "RESOLVE", "UNDISCLOSED");
        }
        var required = permission(request.operation());
        if (!principal.permissions().contains(required) || !currentAuthority.test(required)) {
            return error(403, "FORBIDDEN", "AUTHORIZE", "UNDISCLOSED");
        }
        try {
            LocalSessionAccess access = agent.sessionAccess(principal.actor(), principal.ownerBindingRef(),
                    p -> principal.permissions().contains(SessionPrincipal.Permission.valueOf(p.name()))
                        && currentAuthority.test(SessionPrincipal.Permission.valueOf(p.name())));
            return route(access, principal, request);
        } catch (CommandReadException invalid) {
            return switch (invalid.reason()) {
                case INVALID_REQUEST -> error(400, "INVALID_REQUEST", "DECODE", "NOT_ACCEPTED_THIS_ATTEMPT");
                case REQUEST_TOO_LARGE -> error(413, "REQUEST_TOO_LARGE", "DECODE", "NOT_ACCEPTED_THIS_ATTEMPT");
                case CONTENT_REPRESENTATION_UNAVAILABLE -> error(422, "REQUIRED_GUARANTEE_UNSUPPORTED", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT");
                case INTENT_VERSION_UNAVAILABLE -> error(503, "INTENT_VERSION_UNAVAILABLE", "MATCH", "UNDETERMINED");
                case INTENT_NORMALIZATION_FAILED -> error(503, "INTERNAL_ERROR", "UNKNOWN", "UNDETERMINED");
            };
        } catch (InvalidCursor invalid) {
            return error(400, "INVALID_CURSOR", "OBSERVE", "UNDETERMINED");
        } catch (ReadFailure failure) {
            return readFailure(failure);
        } catch (CompletionException failure) {
            return failure.getCause() instanceof ReadFailure read ? readFailure(read)
                    : error(500, "INTERNAL_ERROR", "UNKNOWN", "UNDETERMINED");
        }
        // Any other exception is handled by the shared transport as undetermined: a command
        // may already have been admitted before a later projection/serialization failure.
    }

    private static Response route(LocalSessionAccess access, SessionPrincipal principal, Request request) {
        return switch (request.operation()) {
            case CREATION_SCOPE -> ok(SessionObservationCodec.encode(await(access.creationScope())));
            case CREATION_COMMAND -> ok(SessionObservationCodec.encode(await(access.creationCommand(
                    CommandLookupRef.of(request.scope().orElseThrow(), key(request))))));
            case FORK_SESSION -> {
                var input=(CommandIntentInput.ForkSession)decode(request,principal);
                yield reply(await(access.forkSession(ParentScopeRef.of(input.parentScope()),input.request(),key(request))));
            }
            case CREATE_SESSION -> {
                var input = (CommandIntentInput.CreateSession) decode(request, principal);
                var r = input.request();
                var creation = CreateSessionRequest.of(r.releaseRef(), r.requiredGuarantees().map(values -> values.stream()
                        .map(g -> GuaranteeRef.of(g.id(), g.version())).toList()),
                        r.requestedLimits().map(l -> CreateSessionRequest.Limits.of(l.maxAcceptedTurns(), l.maxQueuedTurns(), l.maxInputBytesPerCommand())));
                yield reply(await(access.createSession(ParentScopeRef.of(input.parentScope()), creation, key(request))));
            }
            case MATERIAL -> ok(await(access.readContent(request.scope().orElseThrow(), request.materialRef().orElseThrow())));
            case OUTPUTS -> ok(SessionObservationCodec.encode(await(access.outputs(turn(request), cursor(request), PageReadLimits.maximum()))));
            case EFFECTS -> ok(SessionObservationCodec.encode(await(access.effects(turn(request), cursor(request), PageReadLimits.maximum()))));
            case EVENTS -> ok(SessionObservationCodec.encode(await(access.events(session(request), cursor(request), PageReadLimits.maximum()))));
            case SNAPSHOT_PAGE -> ok(SessionObservationCodec.encode(await(access.snapshotPage(session(request),
                    request.snapshotId().orElseThrow(), request.pageId().orElseThrow()))));
            default -> sessionRoute(access, principal, request);
        };
    }

    private static Response sessionRoute(LocalSessionAccess access, SessionPrincipal principal, Request request) {
        try (SessionHandle handle = access.session(session(request))) {
            return switch (request.operation()) {
                case CONTEXT_STATE -> ok(SessionObservationCodec.encode(await(handle.contextState())));
                case CONTEXT_WORK -> ok(SessionObservationCodec.encode(await(handle.contextWork(
                        CommandRef.of(request.scope().orElseThrow(), request.contextCommandId().orElseThrow())))));
                case PREPARE_CONTEXT -> {
                    var input = (CommandIntentInput.PrepareContext) decode(request, principal);
                    yield reply(await(handle.prepareContext(input.request(), key(request))));
                }
                case CANCEL_CONTEXT_WORK -> {
                    var input = (CommandIntentInput.CancelContextWork) decode(request, principal);
                    yield reply(await(handle.cancelContextWork(input.preparation(), key(request))));
                }
                case MEMORY -> ok(SessionObservationCodec.encode(await(handle.memory())));
                case CONTRIBUTE_MEMORY -> {
                    var input = (CommandIntentInput.ContributeMemory) decode(request, principal);
                    yield reply(await(handle.contributeMemory(input.request(), key(request))));
                }
                case REVOKE_MEMORY_SOURCE -> {
                    var input = (CommandIntentInput.RevokeMemorySource) decode(request, principal);
                    yield reply(await(handle.revokeMemorySource(input.request(), key(request))));
                }
                case COMMAND -> ok(SessionObservationCodec.encode(await(handle.command(key(request)))));
                case TURN -> ok(SessionObservationCodec.encode(await(handle.turn(turn(request)))));
                case MODEL_PROGRESS -> ok(SessionObservationCodec.encode(await(handle.modelProgress(turn(request)))));
                case CHILD_WORK -> ok(SessionObservationCodec.encode(await(handle.childWork(
                        CommandRef.of(request.scope().orElseThrow(), request.childCommandId().orElseThrow())))));
                case SUBMIT_CHILD -> {
                    var input = (CommandIntentInput.SubmitChild) decode(request, principal);
                    yield reply(await(handle.submitChild(turn(request), input.request(), key(request))));
                }
                case SETTLE_CHILD_WORK -> {
                    var input = (CommandIntentInput.SettleChildWork) decode(request, principal);
                    yield reply(await(handle.settleChildWork(turn(request), input.request(), key(request))));
                }
                case PAUSE_STATE -> ok(SessionObservationCodec.encode(await(handle.pauseState(turn(request)))));
                case PAUSE_TURN -> {
                    var input = (CommandIntentInput.PauseTurn) decode(request, principal);
                    yield reply(await(handle.pauseTurn(turn(request), input.request(), key(request))));
                }
                case RESUME_TURN -> {
                    var input = (CommandIntentInput.ResumeTurn) decode(request, principal);
                    yield reply(await(handle.resumeTurn(turn(request), input.request(), key(request))));
                }
                case CONFIGURATION -> ok(SessionObservationCodec.encode(await(handle.configuration())));
                case UPDATE_SESSION -> {
                    var input = (CommandIntentInput.UpdateSession) decode(request, principal);
                    yield reply(await(handle.updateSession(input.request(), key(request))));
                }
                case SNAPSHOT -> ok(SessionObservationCodec.encode(await(handle.snapshot())));
                case INTERACTION -> ok(SessionObservationCodec.encode(await(handle.interaction(interaction(request)))));
                case SUBMIT -> {
                    var r = ((CommandIntentInput.Submit) decode(request, principal)).request();
                    var submission = SubmitRequest.of(r.input().content(), r.input().metadata(), r.history().map(LocalSessionEndpoint::history), r.expectedConfigRevision(), r.deadline());
                    if (r.memory().isPresent()) submission = submission.withMemory(r.memory().orElseThrow());
                    if (r.context().isPresent()) submission = submission.withContext(r.context().orElseThrow());
                    yield reply(await(handle.submit(submission, key(request))));
                }
                case CANCEL_TURN -> {
                    decode(request, principal);
                    yield reply(await(handle.cancelTurn(turn(request), key(request))));
                }
                case RESPOND -> {
                    var r = ((CommandIntentInput.Respond) decode(request, principal)).request();
                    var decision = r.decision() instanceof CommandIntentInput.Approve approve
                            ? RespondRequest.approve(r.expectedRevision(), approve.preparedCallRef())
                            : RespondRequest.reject(r.expectedRevision(), ((CommandIntentInput.Reject) r.decision()).reasonCode());
                    yield reply(await(handle.respond(interaction(request), decision, key(request))));
                }
                case CLOSE_NEW_WORK -> {
                    decode(request, principal);
                    yield reply(await(handle.closeNewWork(key(request))));
                }
                case SEAL_COMMANDS -> {
                    decode(request, principal);
                    yield reply(await(handle.sealCommands(key(request))));
                }
                default -> throw new IllegalStateException("Not a Session operation");
            };
        }
    }

    private static CommandIntentInput decode(Request request, SessionPrincipal principal) {
        CommandReadContext context = switch (request.operation()) {
            case FORK_SESSION -> new CommandReadContext.Fork(request.scope().orElseThrow(),principal.actor(),Optional.empty());
            case CREATE_SESSION -> new CommandReadContext.Create(request.scope().orElseThrow(), principal.actor(), Optional.empty());
            case UPDATE_SESSION -> new CommandReadContext.UpdateSession(session(request), principal.actor(), Optional.empty());
            case SUBMIT -> new CommandReadContext.Submit(session(request), principal.actor(), Optional.empty());
            case PREPARE_CONTEXT -> new CommandReadContext.PrepareContext(session(request), principal.actor(), Optional.empty());
            case CANCEL_CONTEXT_WORK -> new CommandReadContext.CancelContextWork(session(request), principal.actor(), Optional.empty());
            case CONTRIBUTE_MEMORY -> new CommandReadContext.ContributeMemory(session(request), principal.actor(), Optional.empty());
            case REVOKE_MEMORY_SOURCE -> new CommandReadContext.RevokeMemorySource(session(request), principal.actor(), Optional.empty());
            case SUBMIT_CHILD -> new CommandReadContext.SubmitChild(turn(request), principal.actor(), Optional.empty());
            case SETTLE_CHILD_WORK -> new CommandReadContext.SettleChildWork(turn(request), principal.actor(), Optional.empty());
            case PAUSE_TURN -> new CommandReadContext.PauseTurn(turn(request), principal.actor(), Optional.empty());
            case RESUME_TURN -> new CommandReadContext.ResumeTurn(turn(request), principal.actor(), Optional.empty());
            case CANCEL_TURN -> new CommandReadContext.Cancel(turn(request), principal.actor(), Optional.empty());
            case RESPOND -> new CommandReadContext.Respond(interaction(request), principal.actor(), Optional.empty());
            case CLOSE_NEW_WORK -> new CommandReadContext.CloseNewWork(session(request), principal.actor(), Optional.empty());
            case SEAL_COMMANDS -> new CommandReadContext.SealCommands(session(request), principal.actor(), Optional.empty());
            default -> throw new IllegalStateException("Not a command");
        };
        // This process-local authority retains one intent contract for its whole incarnation.
        // Decode structure only; original-key matching, defaults, limits and admission stay in it.
        return SelectedCommandReader.forVersion("cfa.command-intent/1")
                .read(request.body().orElseThrow(), context).input();
    }

    private static SubmitRequest.History history(CommandIntentInput.History value) {
        if (value instanceof CommandIntentInput.SerialCommittedAtStart) {
            return SubmitRequest.History.serialCommittedAtStart();
        }
        if (value instanceof CommandIntentInput.ExactCommittedHead exact) {
            return SubmitRequest.History.exactCommittedHead(exact.head());
        }
        throw new IllegalStateException("Unknown retained history intent");
    }

    private static Response reply(CommandReply<?> reply) {
        if (reply instanceof CommandReply.Accepted<?> accepted) {
            return new Response(202, CommandReceiptCodec.encodeAccepted(accepted.receipt()).bytes());
        }
        if (reply instanceof CommandReply.Rejected<?> rejected) {
            return declared(rejected.error());
        }
        var unconfirmed = (CommandReply.AcceptanceUnconfirmed<?>) reply;
        return unconfirmed.errorDeclaration().map(LocalSessionEndpoint::declared)
                .orElseGet(() -> error(503, "ADMISSION_UNCONFIRMED", "COMMIT", "UNDETERMINED"));
    }

    private static Response readFailure(ReadFailure failure) {
        return failure.errorDeclaration().map(LocalSessionEndpoint::declared)
                .orElseGet(() -> error(503, "OBSERVATION_UNAVAILABLE", "OBSERVE", "UNDETERMINED"));
    }

    static Response declared(ErrorInfo error) {
        if ("TURN_BARRIER_PENDING".equals(error.code())) {
            error = ErrorInfo.of("PRECONDITION_FAILED", error.phase(), error.admissionKnowledge(), error.recovery(),
                    error.message(), error.diagnosticRef(), error.commandRef());
        }
        int status = switch (error.code()) {
            case "INVALID_JSON", "INVALID_REQUEST", "INVALID_CURSOR" -> 400;
            case "UNAUTHENTICATED" -> 401;
            case "FORBIDDEN" -> 403;
            case "NOT_FOUND" -> 404;
            case "COMMAND_CONFLICT", "PRECONDITION_FAILED", "SESSION_NEW_WORK_CLOSED", "SESSION_SEALED",
                    "TARGET_NOT_ACTIONABLE", "TARGET_TERMINAL", "ALREADY_RELEASED", "ALREADY_NEW_WORK_CLOSED", "ALREADY_SEALED",
                    "INTERACTION_ALREADY_DECIDED", "INTERACTION_REVISION_CONFLICT", "INTERACTION_PREPARED_CALL_MISMATCH",
                    "VIEW_CHANGED", "CURSOR_GAP" -> 409;
            case "SCOPE_UNAVAILABLE", "SNAPSHOT_EXPIRED", "CURSOR_EXPIRED", "RECEIPT_EXPIRED" -> 410;
            case "REQUEST_TOO_LARGE" -> 413;
            case "JSON_REQUIRED" -> 415;
            case "MATERIAL_UNAVAILABLE", "REQUIRED_GUARANTEE_UNSUPPORTED" -> 422;
            case "COMMAND_CAPACITY" -> 429;
            case "OBSERVATION_UNAVAILABLE", "OBSERVATION_CAPACITY", "INTENT_VERSION_UNAVAILABLE",
                    "SERVICE_UNAVAILABLE", "ADMISSION_UNCONFIRMED", "INTERNAL_ERROR" -> 503;
            default -> 500;
        };
        return new Response(status, SessionObservationCodec.encode(error).bytes());
    }

    private static Response error(int status, String code, String phase, String knowledge) {
        return new Response(status, SessionObservationCodec.encode(ErrorInfo.of(code, ErrorInfo.Phase.valueOf(phase),
                ErrorInfo.AdmissionKnowledge.valueOf(knowledge), List.of(), Optional.empty(), Optional.empty(), Optional.empty())).bytes());
    }

    private static Response ok(CanonicalMaterial material) {
        return ok(material.bytes());
    }

    private static Response ok(byte[] bytes) {
        return new Response(200, bytes);
    }

    private static SessionRef session(Request request) {
        return SessionRef.of(request.scope().orElseThrow(), request.sessionId().orElseThrow());
    }

    private static TurnRef turn(Request request) {
        return TurnRef.of(session(request), request.turnId().orElseThrow());
    }

    private static InteractionRef interaction(Request request) {
        return InteractionRef.of(turn(request), request.interactionId().orElseThrow());
    }

    private static CommandKey key(Request request) {
        return CommandKey.of(request.key().orElseThrow());
    }

    private static String cursor(Request request) {
        String query = request.query().orElseThrow(InvalidCursor::new);
        if (!query.startsWith("cursor=") || query.indexOf('&') >= 0) {
            throw new InvalidCursor();
        }
        try {
            return WireScalars.opaqueRef(query.substring(7), "cursor");
        } catch (IllegalArgumentException failure) {
            throw new InvalidCursor();
        }
    }

    private static SessionPrincipal.Permission permission(Operation operation) {
        return switch (operation) {
            case FORK_SESSION -> SessionPrincipal.Permission.FORK_SESSION;
            case CREATE_SESSION -> SessionPrincipal.Permission.CREATE_SESSION;
            case SUBMIT -> SessionPrincipal.Permission.SUBMIT;
            case PREPARE_CONTEXT -> SessionPrincipal.Permission.PREPARE_CONTEXT;
            case CANCEL_CONTEXT_WORK -> SessionPrincipal.Permission.CANCEL_CONTEXT_WORK;
            case CONTRIBUTE_MEMORY -> SessionPrincipal.Permission.CONTRIBUTE_MEMORY;
            case REVOKE_MEMORY_SOURCE -> SessionPrincipal.Permission.REVOKE_MEMORY_SOURCE;
            case SUBMIT_CHILD -> SessionPrincipal.Permission.SUBMIT_CHILD;
            case SETTLE_CHILD_WORK -> SessionPrincipal.Permission.SETTLE_CHILD_WORK;
            case UPDATE_SESSION -> SessionPrincipal.Permission.UPDATE_SESSION;
            case CANCEL_TURN -> SessionPrincipal.Permission.CANCEL_TURN;
            case PAUSE_TURN -> SessionPrincipal.Permission.PAUSE_TURN;
            case RESUME_TURN -> SessionPrincipal.Permission.RESUME_TURN;
            case RESPOND -> SessionPrincipal.Permission.RESPOND;
            case CLOSE_NEW_WORK -> SessionPrincipal.Permission.CLOSE_NEW_WORK;
            case SEAL_COMMANDS -> SessionPrincipal.Permission.SEAL_COMMANDS;
            default -> SessionPrincipal.Permission.READ;
        };
    }

    private static <T> T await(CompletionStage<T> result) {
        return result.toCompletableFuture().join();
    }

    private static final class InvalidCursor extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
