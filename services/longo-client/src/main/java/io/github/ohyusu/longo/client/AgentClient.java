package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.SessionConfigurationCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.ForkCodec;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.ChildWorkReader;
import io.github.ohyusu.longo.protocol.decode.MemoryReader;
import io.github.ohyusu.longo.protocol.decode.ContextWorkReader;
import io.github.ohyusu.longo.protocol.decode.ContentMaterials;
import io.github.ohyusu.longo.protocol.decode.ErrorEnvelopeReader;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import java.net.http.HttpResponse;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Asynchronous typed access to a trusted Session authority. Each command is sent once.
 * Caller cancellation and close detach local consumers; issued commands continue independently.
 * This client borrows the shared JDK transport and owns no execution resources or command ledger.
 */
public final class AgentClient implements SessionAccess, AutoCloseable {
    private final SessionHttpTransport transport;
    private final CommandIntentInput.IntentActor actor;
    private final ClientOptions options;
    private final AtomicBoolean closed = new AtomicBoolean();

    private AgentClient(ClientOptions options) {
        this.options = Objects.requireNonNull(options, "options");
        transport = new SessionHttpTransport(options.authority(), options.credentials(), options.timeout());
        actor = new CommandIntentInput.IntentActor(options.issuerId(), options.subjectId(),
                CommandIntentInput.ActorKind.valueOf(options.actorKind().name()));
    }

    public static AgentClient open(ClientOptions options) {
        return new AgentClient(options);
    }

    @Override
    public CompletionStage<ParentScopeView> creationScope() {
        requireOpen();
        return observe("/v1/session-scope", null, null, options.maxPageBytes(), ObservationReader::parentScope, view -> true);
    }

    /**
     * Retain this identity before invoking createSession; scope/key never change after a lost reply.
     */
    public CommandLookupRef creationLookup(ParentScopeRef scope, CommandKey key) {
        return CommandLookupRef.of(Objects.requireNonNull(scope, "scope").value(), key);
    }

    @Override
    public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(ParentScopeRef scope,
            CreateSessionRequest request, CommandKey key) {
        requireOpen();
        Objects.requireNonNull(request, "request");
        CommandLookupRef lookup = creationLookup(scope, key);
        var intent = new CommandIntentInput.CreateSession(scope.value(), actor, ForkCodec.creation(request), Optional.empty());
        return command("/v1/sessions", lookup, intent, CommandReceipt.Kind.CREATE_SESSION, CommandReceipt.SessionCreated.class,
                receipt -> CreationReplies.matchesProfile(intent.request(), receipt));
    }

    /** Sends exactly once under the original creation scope/key; a lost reply does not allocate a replacement identity. */
    @Override public CompletionStage<CommandReply<CommandReceipt.SessionForked>> forkSession(ParentScopeRef scope,
            ForkSessionRequest request, CommandKey key) {
        requireOpen();Objects.requireNonNull(request,"request");var lookup=creationLookup(scope,key);
        var input=new CommandIntentInput.ForkSession(scope.value(),actor,request,Optional.empty());
        return command("/v1/session-forks",lookup,input,CommandReceipt.Kind.FORK_SESSION,CommandReceipt.SessionForked.class,
                receipt->CreationReplies.matches(request,receipt));
    }

    @Override
    public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
        requireOpen();
        Objects.requireNonNull(lookup, "lookup");
        return observe("/v1/session-creations/commands", lookup.scope(), lookup.key().value(), options.maxPageBytes(), ObservationReader::commandLookup, value -> value
                    .scope()
                    .equals(lookup.scope())
                && value
                    .commandView()
                    .map(view -> view.receipt().kind() == CommandReceipt.Kind.CREATE_SESSION || view.receipt().kind() == CommandReceipt.Kind.FORK_SESSION)
                    .orElse(true));
    }

    @Override
    public SessionHandle session(SessionRef ref) {
        requireOpen();
        return new Handle(Objects.requireNonNull(ref, "ref"));
    }

    @Override
    public void close() {
        closed.set(true);
    }

    private void requireOpen() {
        if (closed.get()) {
            throw ReadFailure.of(ReadFailure.Reason.CLOSED);
        }
    }

    private <R extends CommandReceipt.Result> CompletionStage<CommandReply<R>> command(String path,
            CommandLookupRef lookup, CommandIntentInput input, CommandReceipt.Kind kind, Class<R> type,
            Predicate<CommandReceipt> target) {
        // All request validation and the exact original identity are fixed before any network send.
        var fingerprint = CommandIntentCodec.encode(input);
        byte[] body = CommandIntentCodec.encodeRequest(input).bytes();
        CompletionStage<HttpResponse<byte[]>> source;
        try {
            source = transport.exchangeAsync(kind == CommandReceipt.Kind.UPDATE_SESSION ? "PATCH" : "POST", path, lookup.scope(), lookup.key().value(), body,
                    options.maxPageBytes());
        } catch (RuntimeException failure) {
            return CompletableFuture.completedFuture(
                    unconfirmed(lookup, CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT, Optional.empty()));
        }
        CompletionStage<CommandReply<R>> classified = source.handle((response, failure) -> {
            if (failure != null) {
                return unconfirmed(lookup, CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT, Optional.empty());
            }
            if (response.statusCode() == 202) {
                try {
                    CommandReceipt receipt = CommandReceiptReader.readAccepted(response.body());
                    if (!jsonResponse(response) || !receipt.commandRef().scope().equals(lookup.scope())
                            || receipt.kind() != kind
                            || !receipt.intentFingerprint().version().equals(CommandIntentCodec.INTENT_VERSION)
                            || !receipt.intentFingerprint().digest().equals(fingerprint.digest())
                            || !target.test(receipt)) {
                        throw new IllegalArgumentException("Reply does not match original command");
                    }
                    return CommandReply.Accepted.of(lookup, receipt, type);
                } catch (IllegalArgumentException invalid) {
                    return unconfirmed(lookup, CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY, Optional.empty());
                }
            }
            Optional<ErrorEnvelopeReader.DecodedError> decoded = error(response);
            if (decoded.isEmpty()) {
                return unconfirmed(lookup, CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY, Optional.empty());
            }
            var statement = decoded.orElseThrow();
            ErrorInfo declared = statement.error();
            if (statement.codeSupport() != ErrorEnvelopeReader.CodeSupport.KNOWN
                    || !statusMatches(response.statusCode(), declared.code())
                    || !matchesCommand(kind, input, declared.code())
                    || declared.commandRef().map(ref -> !lookup.scope().equals(ref.scope())).orElse(false)) {
                return unconfirmed(lookup, CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY,
                        Optional.of(declared));
            }
            if (declared.admissionKnowledge() == ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT
                    || declared.admissionKnowledge() == ErrorInfo.AdmissionKnowledge.KEY_OCCUPIED_BY_OTHER_INTENT) {
                return CommandReply.Rejected.<R>of(lookup, declared);
            }
            return unconfirmed(lookup,
                    declared.admissionKnowledge() == ErrorInfo.AdmissionKnowledge.UNDISCLOSED
                    ? CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDISCLOSED
                    : CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDETERMINED, Optional.of(declared));
        });
        return detached(classified);
    }

    private static <R extends CommandReceipt.Result> CommandReply<R> unconfirmed(CommandLookupRef lookup,
            CommandReply.AcceptanceUnconfirmed.Reason reason, Optional<ErrorInfo> error) {
        return CommandReply.AcceptanceUnconfirmed.of(lookup, reason, error);
    }

    private <T> CompletionStage<T> observe(String path, String scope, String key, int maximum, Function<byte[], T> read,
            Predicate<T> association) {
        CompletionStage<HttpResponse<byte[]>> source;
        try {
            source = transport.exchangeAsync("GET", path, scope, key, null, maximum);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(ReadFailure.of(ReadFailure.Reason.TRANSPORT));
        }
        return detached(source.handle((response, failure) -> {
            if (failure != null) {
                throw ReadFailure.of(SessionHttpTransport.exceededResponseLimit(failure)
                        ? ReadFailure.Reason.BYTE_LIMIT : ReadFailure.Reason.TRANSPORT);
            }
            if (response.statusCode() != 200) {
                throw readError(response, scope);
            }
            try {
                if (!jsonResponse(response)) {
                    throw new IllegalArgumentException("Unexpected media type");
                }
                T value = read.apply(response.body());
                if (!association.test(value)) {
                    throw new IllegalArgumentException("Observation association mismatch");
                }
                return value;
            } catch (IllegalArgumentException invalid) {
                throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
            }
        }));
    }

    private static ReadFailure readError(HttpResponse<byte[]> response, String requestedScope) {
        Optional<ErrorEnvelopeReader.DecodedError> decoded = error(response);
        if (decoded.isEmpty()) {
            return ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
        }
        var value = decoded.orElseThrow();
        ErrorInfo declaration = value.error();
        boolean readPhase = switch (declaration.phase()) {
            case DECODE, AUTHENTICATE, AUTHORIZE, RESOLVE, LOOKUP, OBSERVE, UNKNOWN -> true;
            case MATCH, ADMIT, COMMIT -> false;
        };
        boolean sameScope = declaration
            .commandRef()
            .map(ref -> ref.scope().equals(requestedScope))
            .orElse(true);
        boolean verified = value.codeSupport() == ErrorEnvelopeReader.CodeSupport.KNOWN
                && statusMatches(response.statusCode(), declaration.code()) && readPhase && sameScope;
        // Unrecognized or context-inconsistent statements remain diagnostics, not authoritative read errors.
        return ReadFailure.of(verified ? ReadFailure.Reason.AUTHORITY_ERROR : ReadFailure.Reason.INVALID_REPLY,
                declaration);
    }

    private static Optional<ErrorEnvelopeReader.DecodedError> error(HttpResponse<byte[]> response) {
        try {
            return jsonResponse(response)
                    ? Optional.of(ErrorEnvelopeReader.read(response.body(), 4_194_304))
                    : Optional.empty();
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    private static boolean jsonResponse(HttpResponse<?> response) {
        return response.headers().allValues("Content-Type").size() == 1
                && response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0]
                    .trim()
                    .equalsIgnoreCase("application/json");
    }

    // An internally consistent declaration for a different operation is not evidence of non-admission.
    private static boolean matchesCommand(CommandReceipt.Kind kind, CommandIntentInput input, String code) {
        return switch (code) {
            case "INTERACTION_ALREADY_DECIDED", "INTERACTION_REVISION_CONFLICT" -> kind == CommandReceipt.Kind.RESPOND;
            case "INTERACTION_PREPARED_CALL_MISMATCH" -> input instanceof CommandIntentInput.Respond response
                    && response.request().decision() instanceof CommandIntentInput.Approve;
            case "ALREADY_RELEASED" -> kind == CommandReceipt.Kind.RESUME_TURN
                    || kind == CommandReceipt.Kind.CANCEL_CONTEXT_WORK;
            case "ALREADY_NEW_WORK_CLOSED" -> kind == CommandReceipt.Kind.CLOSE_NEW_WORK;
            // Local boundary commands both report ALREADY_SEALED. Managed close reports SESSION_SEALED.
            case "ALREADY_SEALED" -> kind == CommandReceipt.Kind.SEAL_COMMANDS
                    || kind == CommandReceipt.Kind.CLOSE_NEW_WORK;
            case "SESSION_SEALED" -> kind != CommandReceipt.Kind.SEAL_COMMANDS
                    && kind != CommandReceipt.Kind.CREATE_SESSION;
            case "SESSION_NEW_WORK_CLOSED" -> switch (kind) {
                // CREATE and FORK both allocate in a parent scope that can close to new sessions.
                case CREATE_SESSION, FORK_SESSION, SUBMIT, SUBMIT_CHILD, CONTRIBUTE_MEMORY, PREPARE_CONTEXT -> true;
                default -> false;
            };
            case "TARGET_TERMINAL" -> switch (kind) {
                case CANCEL_TURN, PAUSE_TURN, RESUME_TURN, RESPOND, SUBMIT_CHILD, SETTLE_CHILD_WORK,
                        PREPARE_CONTEXT, CANCEL_CONTEXT_WORK -> true;
                default -> false;
            };
            case "TARGET_NOT_ACTIONABLE" -> kind == CommandReceipt.Kind.PREPARE_CONTEXT
                    || kind == CommandReceipt.Kind.CANCEL_CONTEXT_WORK;
            default -> true;
        };
    }

    private static boolean statusMatches(int status, String code) {
        return switch (code) {
            case "INVALID_JSON", "INVALID_REQUEST", "INVALID_CURSOR" -> status == 400;
            case "REQUEST_TOO_LARGE" -> status == 413;
            case "JSON_REQUIRED" -> status == 415;
            case "UNAUTHENTICATED" -> status == 401;
            case "FORBIDDEN" -> status == 403;
            case "NOT_FOUND" -> status == 404;
            case "COMMAND_CONFLICT", "PRECONDITION_FAILED", "SESSION_NEW_WORK_CLOSED", "SESSION_SEALED",
                    "TARGET_NOT_ACTIONABLE", "TARGET_TERMINAL", "ALREADY_RELEASED", "ALREADY_NEW_WORK_CLOSED", "ALREADY_SEALED",
                    "VIEW_CHANGED", "CURSOR_GAP", "INTERACTION_ALREADY_DECIDED", "INTERACTION_REVISION_CONFLICT",
                    "INTERACTION_PREPARED_CALL_MISMATCH" -> status == 409;
            case "REQUIRED_GUARANTEE_UNSUPPORTED", "MATERIAL_UNAVAILABLE" -> status == 422;
            case "OBSERVATION_UNAVAILABLE" -> status == 422 || status == 503;
            case "COMMAND_CAPACITY" -> status == 429;
            case "SCOPE_UNAVAILABLE", "RECEIPT_EXPIRED", "SNAPSHOT_EXPIRED", "CURSOR_EXPIRED" -> status == 410;
            case "INTERNAL_ERROR" -> status == 500 || status == 503;
            case "ADMISSION_UNCONFIRMED", "INTENT_VERSION_UNAVAILABLE", "OBSERVATION_CAPACITY", "SERVICE_UNAVAILABLE" -> status == 503;
            default -> false;
        };
    }

    /**
     * A cancellation of this returned future has no path to the transport or business request.
     */
    private static <T> CompletionStage<T> detached(CompletionStage<T> source) {
        CompletableFuture<T> consumer = new CompletableFuture<>();
        source.whenComplete((value, failure) -> {
            if (failure == null) {
                consumer.complete(value);
            } else {
                consumer.completeExceptionally(failure);
            }
        });
        return consumer;
    }

    private static String sessionPath(SessionRef ref) {
        return "/v1/sessions/" + SessionHttpTransport.segment(ref.sessionId());
    }

    private static String turnPath(TurnRef ref) {
        return sessionPath(ref.sessionRef()) + "/turns/" + SessionHttpTransport.segment(ref.turnId());
    }

    private static SessionRef targetSession(CommandReceipt receipt) {
        var result = receipt.result();
        if (result instanceof CommandReceipt.SessionForked value) return value.sessionRef();
        if (result instanceof CommandReceipt.SessionCreated value) {
            return value.sessionRef();
        }
        if (result instanceof CommandReceipt.SessionUpdated value) {
            return value.configuration().sessionRef();
        }
        if (result instanceof CommandReceipt.TurnAccepted value) {
            return value.turnRef().sessionRef();
        }
        if (result instanceof CommandReceipt.TurnTargeted value) {
            return value.turnRef().sessionRef();
        }
        if (result instanceof CommandReceipt.ContextWorkAccepted value) return value.originTurn().sessionRef();
        if (result instanceof CommandReceipt.ContextWorkTargeted value) return value.sessionRef();
        if (result instanceof CommandReceipt.MemoryClaimCommitted value) return value.sessionRef();
        if (result instanceof CommandReceipt.MemorySourceRevoked value) return value.sessionRef();
        if (result instanceof CommandReceipt.ChildWorkAccepted value) return value.parentTurn().sessionRef();
        if (result instanceof CommandReceipt.ChildWorkTargeted value) return value.parentTurn().sessionRef();
        if (result instanceof CommandReceipt.PauseCauseTargeted value) return value.turnRef().sessionRef();
        if (result instanceof CommandReceipt.InteractionTargeted value) {
            return value.interactionRef().turnRef().sessionRef();
        }
        return ((CommandReceipt.SessionBoundaryTargeted) result).sessionRef();
    }

    private final class Handle implements SessionHandle {
        private final SessionRef ref;
        private final AtomicBoolean detached = new AtomicBoolean();

        Handle(SessionRef ref) {
            this.ref = ref;
        }

        @Override
        public SessionRef ref() {
            return ref;
        }

        @Override
        public void close() {
            detached.set(true);
        }

        private void ready() {
            requireOpen();
            if (detached.get()) {
                throw ReadFailure.of(ReadFailure.Reason.DETACHED);
            }
        }

        private void target(SessionRef target) {
            ready();
            if (!ref.equals(target)) {
                throw new IllegalArgumentException("Target belongs to another Session");
            }
        }

        private CommandLookupRef lookup(CommandKey key) {
            return CommandLookupRef.of(ref.scope(), key);
        }

        @Override
        public CompletionStage<ContextStateResponse> contextState() {
            ready();
            return observe(sessionPath(ref) + "/context", ref.scope(), null, options.maxPageBytes(),
                    ContextWorkReader::state, value -> value.sessionRef().equals(ref));
        }

        @Override
        public CompletionStage<ContextWorkResponse> contextWork(CommandRef preparation) {
            ready(); Objects.requireNonNull(preparation, "preparation");
            if (!ref.scope().equals(preparation.scope())) throw new IllegalArgumentException("Context preparation belongs to another scope");
            return observe(sessionPath(ref) + "/context/work/" + SessionHttpTransport.segment(preparation.commandId()), ref.scope(), null, options.maxPageBytes(),
                    ContextWorkReader::read, value -> value.preparation().commandRef().equals(preparation)
                            && value.request().originTurn().sessionRef().equals(ref));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.ContextWorkAccepted>> prepareContext(ContextPreparationRequest request, CommandKey key) {
            ready(); Objects.requireNonNull(request, "request"); target(request.originTurn().sessionRef());
            var input = new CommandIntentInput.PrepareContext(ref, actor, request, Optional.empty());
            return AgentClient.this.command(sessionPath(ref) + "/context/preparations", lookup(key), input,
                    CommandReceipt.Kind.PREPARE_CONTEXT, CommandReceipt.ContextWorkAccepted.class,
                    receipt -> ContextReplies.matches(input, receipt));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.ContextWorkTargeted>> cancelContextWork(CommandRef preparation, CommandKey key) {
            ready(); Objects.requireNonNull(preparation, "preparation");
            var input = new CommandIntentInput.CancelContextWork(ref, actor, preparation, Optional.empty());
            return AgentClient.this.command(sessionPath(ref) + "/context/cancellations", lookup(key), input,
                    CommandReceipt.Kind.CANCEL_CONTEXT_WORK, CommandReceipt.ContextWorkTargeted.class,
                    receipt -> ContextReplies.matches(input, receipt));
        }

        @Override
        public CompletionStage<MemoryScopeResponse> memory() {
            ready();
            return observe(sessionPath(ref) + "/memory", ref.scope(), null, options.maxPageBytes(),
                    MemoryReader::read, value -> value.sessionRef().equals(ref));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.MemoryClaimCommitted>> contributeMemory(
                MemoryWriteRequest request, CommandKey key) {
            ready();
            Objects.requireNonNull(request, "request");
            var input = new CommandIntentInput.ContributeMemory(ref, actor, request, Optional.empty());
            return AgentClient.this.command(sessionPath(ref) + "/memory/claims", lookup(key), input,
                    CommandReceipt.Kind.CONTRIBUTE_MEMORY, CommandReceipt.MemoryClaimCommitted.class,
                    receipt -> MemoryReplies.matches(input, receipt));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.MemorySourceRevoked>> revokeMemorySource(
                MemoryRevokeRequest request, CommandKey key) {
            ready();
            Objects.requireNonNull(request, "request");
            var input = new CommandIntentInput.RevokeMemorySource(ref, actor, request, Optional.empty());
            return AgentClient.this.command(sessionPath(ref) + "/memory/source-revocations", lookup(key), input,
                    CommandReceipt.Kind.REVOKE_MEMORY_SOURCE, CommandReceipt.MemorySourceRevoked.class,
                    receipt -> MemoryReplies.matches(input, receipt));
        }

        @Override
        public CompletionStage<SessionConfigurationResponse> configuration() {
            ready();
            return observe(sessionPath(ref) + "/configuration", ref.scope(), null, options.maxPageBytes(),
                    ObservationReader::configuration, value -> value.configuration().sessionRef().equals(ref));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.SessionUpdated>> updateSession(UpdateSessionRequest request,
                CommandKey key) {
            ready();
            Objects.requireNonNull(request, "request");
            return AgentClient.this.command(sessionPath(ref) + "/configuration", lookup(key),
                    new CommandIntentInput.UpdateSession(ref, actor, request, Optional.empty()),
                    CommandReceipt.Kind.UPDATE_SESSION, CommandReceipt.SessionUpdated.class, receipt -> {
                        var updated = ((CommandReceipt.SessionUpdated) receipt.result()).configuration();
                        if (!updated.sessionRef().equals(ref) || updated.revision() - 1 != request.expectedRevision()) {
                            return false;
                        }
                        if (request.expectedRevision() == 0) {
                            // The creation ceiling determines the entire initial configuration and its digest.
                            var initial = SessionConfiguration.initial(ref, updated.ceiling());
                            return initial.updated(request, receipt.commandRef(), receipt.admittedRevision()).equals(updated);
                        }
                        // Applying the same explicit sets and resets must leave their reported values unchanged.
                        var limits = updated.runLimits();
                        var expected = request.apply(limits, updated.ceiling());
                        return SessionConfigurationCodec.limits(limits).equals(SessionConfigurationCodec.limits(expected));
                    });
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.TurnAccepted>> submit(SubmitRequest request, CommandKey key) {
            ready();
            Objects.requireNonNull(request, "request");
            var history = request
                .history()
                .<CommandIntentInput.History>map(value -> value.kind() == SubmitRequest.History.Kind.SERIAL_COMMITTED_AT_START
                        ? new CommandIntentInput.SerialCommittedAtStart()
                        : new CommandIntentInput.ExactCommittedHead(value.head().orElseThrow()));
            var raw = new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(),
                            request.metadata()), history, request.expectedConfigRevision(), request.deadline(), request.memory(), request.context());
            return AgentClient.this.command(sessionPath(ref) + "/turns", lookup(key), new CommandIntentInput.Submit(ref,
                    actor, raw, Optional.empty()), CommandReceipt.Kind.SUBMIT, CommandReceipt.TurnAccepted.class, receipt -> targetSession(
                    receipt)
                .equals(ref));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.ChildWorkAccepted>> submitChild(TurnRef parentTurn,
                ChildSubmitRequest request, CommandKey key) {
            Objects.requireNonNull(parentTurn, "parentTurn"); target(parentTurn.sessionRef());
            Objects.requireNonNull(request, "request");
            return AgentClient.this.command(turnPath(parentTurn) + "/child-work", lookup(key),
                    new CommandIntentInput.SubmitChild(parentTurn, actor, request, Optional.empty()),
                    CommandReceipt.Kind.SUBMIT_CHILD, CommandReceipt.ChildWorkAccepted.class, receipt -> {
                        var accepted = (CommandReceipt.ChildWorkAccepted) receipt.result();
                        if (!accepted.parentTurn().equals(parentTurn)) return false;
                        if (request.destination() instanceof ChildDestination.FollowUp followUp)
                            return accepted.linkCommand().equals(followUp.linkCommand())
                                    && accepted.goalRevision() - 1 == followUp.expectedGoalRevision();
                        return accepted.linkCommand().equals(receipt.commandRef()) && accepted.goalRevision() == 1;
                    });
        }

        @Override
        public CompletionStage<ChildWorkResponse> childWork(CommandRef originalChildCommand) {
            ready(); Objects.requireNonNull(originalChildCommand, "originalChildCommand");
            if (!ref.scope().equals(originalChildCommand.scope()))
                throw new IllegalArgumentException("Child command belongs to another scope");
            return observe(sessionPath(ref) + "/child-work/" + SessionHttpTransport.segment(originalChildCommand.commandId()),
                    ref.scope(), null, options.maxPageBytes(), ChildWorkReader::read,
                    value -> value.workCommand().equals(originalChildCommand) && value.parentTurn().sessionRef().equals(ref));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.ChildWorkTargeted>> settleChildWork(TurnRef parentTurn,
                ChildSettlementRequest request, CommandKey key) {
            Objects.requireNonNull(parentTurn, "parentTurn"); target(parentTurn.sessionRef());
            Objects.requireNonNull(request, "request");
            return AgentClient.this.command(turnPath(parentTurn) + "/child-work/settlements", lookup(key),
                    new CommandIntentInput.SettleChildWork(parentTurn, actor, request, Optional.empty()),
                    CommandReceipt.Kind.SETTLE_CHILD_WORK, CommandReceipt.ChildWorkTargeted.class, receipt -> {
                        var accepted = (CommandReceipt.ChildWorkTargeted) receipt.result();
                        return accepted.parentTurn().equals(parentTurn)
                                && accepted.expectedWorkRevision() == request.expectedWorkRevision();
                    });
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.TurnTargeted>> cancelTurn(TurnRef turn, CommandKey key) {
            Objects.requireNonNull(turn, "turn");
            target(turn.sessionRef());
            return AgentClient.this.command(turnPath(turn) + "/cancel", lookup(key), new CommandIntentInput.CancelTurn(turn,
                    actor, Optional.empty()), CommandReceipt.Kind.CANCEL_TURN, CommandReceipt.TurnTargeted.class, receipt -> ((CommandReceipt.TurnTargeted) receipt.result())
                .turnRef()
                .equals(turn));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.PauseCauseTargeted>> pauseTurn(TurnRef turn,
                PauseTurnRequest request, CommandKey key) {
            Objects.requireNonNull(turn, "turn");
            target(turn.sessionRef());
            Objects.requireNonNull(request, "request");
            return AgentClient.this.command(turnPath(turn) + "/pause", lookup(key),
                new CommandIntentInput.PauseTurn(turn, actor, request, Optional.empty()),
                CommandReceipt.Kind.PAUSE_TURN, CommandReceipt.PauseCauseTargeted.class,
                receipt -> ((CommandReceipt.PauseCauseTargeted) receipt.result()).turnRef().equals(turn));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.PauseCauseTargeted>> resumeTurn(TurnRef turn,
                ResumeTurnRequest request, CommandKey key) {
            Objects.requireNonNull(turn, "turn");
            target(turn.sessionRef());
            Objects.requireNonNull(request, "request");
            return AgentClient.this.command(turnPath(turn) + "/resume", lookup(key),
                new CommandIntentInput.ResumeTurn(turn, actor, request, Optional.empty()),
                CommandReceipt.Kind.RESUME_TURN, CommandReceipt.PauseCauseTargeted.class,
                receipt -> ((CommandReceipt.PauseCauseTargeted) receipt.result()).causeRef().equals(request.causeRef())
                    && ((CommandReceipt.PauseCauseTargeted) receipt.result()).turnRef().equals(turn));
        }

        @Override
        public CompletionStage<TurnPauseResponse> pauseState(TurnRef turn) {
            Objects.requireNonNull(turn, "turn");
            target(turn.sessionRef());
            return observe(turnPath(turn) + "/pause", ref.scope(), null, options.maxPageBytes(),
                ObservationReader::pauseState, value -> value.turnRef().equals(turn));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.InteractionTargeted>> respond(InteractionRef interaction,
                RespondRequest request, CommandKey key) {
            Objects.requireNonNull(interaction, "interaction");
            target(interaction.turnRef().sessionRef());
            Objects.requireNonNull(request, "request");
            CommandIntentInput.Decision decision = request.decision() == RespondRequest.Decision.APPROVE
                    ? new CommandIntentInput.Approve(request.preparedCallRef().orElseThrow())
                    : new CommandIntentInput.Reject(request.reasonCode().orElseThrow());
            return AgentClient.this.command(turnPath(interaction.turnRef()) + "/interactions/"
                    + SessionHttpTransport.segment(interaction.interactionId()) + "/responses", lookup(key), new CommandIntentInput.Respond(interaction,
                            actor, new CommandIntentInput.RespondRequest(request.expectedRevision(), decision),
                            Optional.empty()), CommandReceipt.Kind.RESPOND, CommandReceipt.InteractionTargeted.class, receipt -> ((CommandReceipt.InteractionTargeted) receipt.result())
                .interactionRef()
                .equals(interaction));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.SessionBoundaryTargeted>> closeNewWork(CommandKey key) {
            ready();
            return AgentClient.this.command(sessionPath(ref) + "/close-new-work", lookup(key), new CommandIntentInput.CloseNewWork(ref,
                    actor, Optional.empty()), CommandReceipt.Kind.CLOSE_NEW_WORK, CommandReceipt.SessionBoundaryTargeted.class, receipt -> targetSession(
                    receipt)
                .equals(ref));
        }

        @Override
        public CompletionStage<CommandReply<CommandReceipt.SessionBoundaryTargeted>> sealCommands(CommandKey key) {
            ready();
            return AgentClient.this.command(sessionPath(ref) + "/seal-commands", lookup(key), new CommandIntentInput.SealCommands(ref,
                    actor, Optional.empty()), CommandReceipt.Kind.SEAL_COMMANDS, CommandReceipt.SessionBoundaryTargeted.class, receipt -> targetSession(
                    receipt)
                .equals(ref));
        }

        @Override
        public CompletionStage<CommandLookup> command(CommandKey key) {
            ready();
            Objects.requireNonNull(key, "key");
            return observe(sessionPath(ref) + "/commands", ref.scope(), key.value(), options.maxPageBytes(), ObservationReader::commandLookup, value -> value
                        .scope()
                        .equals(ref.scope())
                    && value.commandView().map(v -> targetSession(v.receipt()).equals(ref)).orElse(true));
        }

        @Override
        public CompletionStage<TurnResponse> turn(TurnRef turn) {
            Objects.requireNonNull(turn, "turn");
            target(turn.sessionRef());
            return observe(turnPath(turn), ref.scope(), null, options.maxPageBytes(), ObservationReader::turn, value -> value
                .turn()
                .turnRef()
                .equals(turn));
        }

        @Override
        public CompletionStage<ModelProgressResponse> modelProgress(TurnRef turn) {
            Objects.requireNonNull(turn, "turn");
            target(turn.sessionRef());
            return observe(turnPath(turn) + "/model-progress", ref.scope(), null, options.maxPageBytes(),
                    ObservationReader::modelProgress, value -> value.turnRef().equals(turn));
        }

        @Override
        public CompletionStage<InteractionResponse> interaction(InteractionRef interaction) {
            Objects.requireNonNull(interaction, "interaction");
            target(interaction.turnRef().sessionRef());
            return observe(turnPath(interaction.turnRef()) + "/interactions/"
                    + SessionHttpTransport.segment(interaction.interactionId()), ref.scope(), null, options.maxPageBytes(), ObservationReader::interaction, value -> value
                .interaction()
                .interactionRef()
                .equals(interaction));
        }

        private <T> CompletionStage<T> observePage(String path, PageReadLimits limits, Function<byte[], T> decode,
                Consumer<T> requireCursorMatch, ToIntFunction<T> itemCount) {
            return observe(path, ref.scope(), null, Math.min(limits.maxBytes(), options.maxPageBytes()), decode, value -> {
                requireCursorMatch.accept(value);
                if (itemCount.applyAsInt(value) > limits.maxItems()) {
                    throw ReadFailure.of(ReadFailure.Reason.ITEM_LIMIT);
                }
                return true;
            });
        }

        @Override
        public CompletionStage<OutputPage> outputs(OutputCursor cursor, PageReadLimits page) {
            Objects.requireNonNull(cursor, "cursor");
            target(cursor.turnRef().sessionRef());
            Objects.requireNonNull(page, "page");
            return observePage(turnPath(cursor.turnRef()) + "/outputs?cursor=" + SessionHttpTransport.segment(cursor.token()),
                    page, ObservationReader::outputs, cursor::requirePage, value -> value.items().size());
        }

        @Override
        public CompletionStage<EffectPage> effects(EffectCursor cursor, PageReadLimits page) {
            Objects.requireNonNull(cursor, "cursor");
            target(cursor.turnRef().sessionRef());
            Objects.requireNonNull(page, "page");
            return observePage(turnPath(cursor.turnRef()) + "/effects?cursor=" + SessionHttpTransport.segment(cursor.token()),
                    page, ObservationReader::effects, cursor::requirePage, value -> value.items().size());
        }

        @Override
        public CompletionStage<SessionSnapshot> snapshot() {
            ready();
            return observe(sessionPath(ref), ref.scope(), null, options.maxPageBytes(), ObservationReader::snapshot, value -> ref.equals(value.sessionRef()));
        }

        @Override
        public CompletionStage<SnapshotPage> snapshotPage(SnapshotPageRef page) {
            Objects.requireNonNull(page, "page");
            target(page.sessionRef());
            return observe(sessionPath(ref) + "/snapshots/" + SessionHttpTransport.segment(page.snapshotRef())
                    + "/pages/" + SessionHttpTransport.segment(page.token()), ref.scope(), null, options.maxPageBytes(), ObservationReader::snapshotPage, value -> {
                page.requirePage(value);
                if (value instanceof SnapshotPage.Commands commands) {
                    return commands
                        .items()
                        .stream()
                        .allMatch(v -> targetSession(v.receipt()).equals(ref));
                }
                if (value instanceof SnapshotPage.Turns turns) {
                    return turns
                        .items()
                        .stream()
                        .allMatch(v -> v.turnRef().sessionRef().equals(ref));
                }
                return ((SnapshotPage.Interactions) value)
                    .items()
                    .stream()
                    .allMatch(v -> v.interactionRef().turnRef().sessionRef().equals(ref));
            });
        }

        @Override
        public CompletionStage<EventPage> events(EventCursor cursor, PageReadLimits page) {
            Objects.requireNonNull(cursor, "cursor");
            target(cursor.sessionRef());
            Objects.requireNonNull(page, "page");
            return observePage(sessionPath(ref) + "/events?cursor=" + SessionHttpTransport.segment(cursor.token()),
                    page, ObservationReader::events, cursor::requirePage, value -> value.events().size());
        }

        @Override
        public CompletionStage<PublicContent> content(PublicMaterialRef material, ContentReadOptions readOptions) {
            ready();
            Objects.requireNonNull(material, "material");
            Objects.requireNonNull(readOptions, "readOptions");
            int maximum = Math.min(readOptions.maxBytes(), options.maxContentBytes());
            if (material.kind() == PublicMaterialRef.Kind.EFFECT_EVIDENCE) {
                maximum = Math.min(maximum,
                        PublicContentCodec.MAX_EFFECT_EVIDENCE_BYTES);
            }
            if (material.expectedByteLength().isPresent() && material.expectedByteLength().getAsLong() > maximum) {
                return CompletableFuture.failedFuture(ReadFailure.of(ReadFailure.Reason.BYTE_LIMIT));
            }
            return observe("/v1/materials/" + SessionHttpTransport.segment(material.digest()), ref.scope(), null, maximum, bytes -> decodeContent(material,
                    bytes), value -> true);
        }
    }

    private static PublicContent decodeContent(PublicMaterialRef ref, byte[] bytes) {
        return switch (ref.kind()) {
            case MESSAGE -> PublicContent.Message.of(ref,
                    ContentMaterials.readMessagePayload(bytes, ref.digest(),
                            ref.expectedByteLength().orElse(bytes.length)).content());
            case TOOL_RESULT -> PublicContent.ToolResult.of(ref,
                    ContentMaterials.readToolResultPayload(bytes, ref.digest(),
                            ref.expectedByteLength().orElse(bytes.length)).payload());
            case ARTIFACT_DESCRIPTOR -> PublicContent.Artifact.of(ref,
                    ContentMaterials
                        .readArtifactDescriptor(bytes, ref.digest(), ref.expectedByteLength().orElse(bytes.length))
                        .descriptor());
            case EFFECT_EVIDENCE -> PublicContent.EffectEvidence.of(ref,
                    ContentMaterials.readEffectEvidence(bytes, ref.digest(),
                            ref.expectedByteLength().orElse(bytes.length)).evidence());
            case PREPARED_CALL_VIEW -> PublicContent.PreparedCall.of(ref,
                    ContentMaterials.readPreparedCallView(bytes, ref.digest(),
                            ref.expectedByteLength().orElse(bytes.length)).view());
        };
    }
}
