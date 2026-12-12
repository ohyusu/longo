package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Product consumer of one configured Session authority. Client outbox and navigation are local projections;
 * receipts, history, Turn execution and interactions remain owned by the original SessionAccess. @hidden
 */
public final class ProductSessionService implements AutoCloseable {
    public enum WorkspaceReadinessState { READY, NOT_READY, WAITING_FOR_CAPACITY, UNKNOWN }

    public enum WorkspacePreparationFailureReason { VOLUME_SPACE_BUDGET_EXCEEDED, PREPARATION_FAILED }

    /**
     * One current fixed-worker attempt with confirmed FAILED observation and settlement. This does not
     * cover a later command-setup failure, make the Session permanently failed, or authorize a retry.
     */
    public record WorkspacePreparationFailure(UUID operationId, UUID attemptId,
            WorkspacePreparationFailureReason reasonCode) {
        public WorkspacePreparationFailure {
            Objects.requireNonNull(operationId, "operationId");
            Objects.requireNonNull(attemptId, "attemptId");
            Objects.requireNonNull(reasonCode, "reasonCode");
        }
    }

    /** A current observation bound to the complete Session; never an admission receipt or a write grant. */
    public record WorkspaceReadiness(SessionRef sessionRef, WorkspaceReadinessState state,
            Optional<WorkspacePreparationFailure> preparationFailure) {
        public WorkspaceReadiness(SessionRef sessionRef, WorkspaceReadinessState state) {
            this(sessionRef, state, Optional.empty());
        }
        public WorkspaceReadiness {
            Objects.requireNonNull(sessionRef, "sessionRef");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(preparationFailure, "preparationFailure");
            if (state != WorkspaceReadinessState.NOT_READY && preparationFailure.isPresent())
                throw new IllegalArgumentException("Preparation failure requires NOT_READY");
        }
    }

    /** Projection failure never changes an authoritative accepted result into unknown admission. */
    public record Exchange<R extends CommandReceipt.Result>(CommandReply<R> command, Optional<String> projectionFailure) {
        public Exchange {
            Objects.requireNonNull(command, "command");
            Objects.requireNonNull(projectionFailure, "projectionFailure");
        }
    }

    private final ProductSessionAssembly assembly;
    private final ProductSessionCatalog catalog;
    private final AtomicBoolean closed = new AtomicBoolean();

    public ProductSessionService(ProductSessionAssembly assembly) {
        this.assembly = Objects.requireNonNull(assembly, "assembly");
        catalog = new ProductSessionCatalog(assembly);
    }

    public CompletionStage<ParentScopeView> creationScope() {
        requireOpen();
        return assembly.access().creationScope();
    }

    /** First call persists intent before send. Repeated original calls reconcile by lookup; absence never redispatches. */
    public CompletionStage<Exchange<CommandReceipt.SessionCreated>> create(ParentScopeRef scope,
            CreateSessionRequest request, CommandKey key) {
        requireOpen();
        assembly.requireRelease(Objects.requireNonNull(request, "request"));
        var lookup = CommandLookupRef.of(scope.value(), key);
        var input = createInput(scope, request);
        var intent = catalog.prepare(lookup, Optional.empty(), CommandReceipt.Kind.CREATE_SESSION, input);
        return intent.first()
                ? dispatch(intent, () -> assembly.access().createSession(scope, request, key))
                : reconcile(intent, CommandReceipt.SessionCreated.class, () -> assembly.access().creationCommand(lookup));
    }

    public CompletionStage<Exchange<CommandReceipt.SessionForked>> fork(ParentScopeRef scope,
            ForkSessionRequest request, CommandKey key) {
        requireOpen();
        assembly.requireRelease(Objects.requireNonNull(request, "request").target());
        catalog.requireProjection(request.source());
        var lookup = CommandLookupRef.of(scope.value(), key);
        var intent = catalog.prepare(lookup, Optional.empty(), CommandReceipt.Kind.FORK_SESSION,
                new CommandIntentInput.ForkSession(scope.value(), assembly.actor(), request, Optional.empty()));
        return intent.first()
                ? dispatch(intent, () -> assembly.access().forkSession(scope, request, key))
                : reconcile(intent, CommandReceipt.SessionForked.class, () -> assembly.access().creationCommand(lookup));
    }

    /** Read from the current configured authority; cached copies never substitute for current disclosure. */
    public CompletionStage<CommandLookup> creationCommand(CommandLookupRef original) {
        requireOpen();
        Objects.requireNonNull(original, "original");
        return assembly.access().creationCommand(original);
    }

    /**
     * Reads original creation, resource binding, preparation and current submit permission without
     * persisting an intent or dispatching work. An unverifiable observation is UNKNOWN. READY can
     * become stale immediately; every new submit still performs its original resource checks.
     */
    public CompletionStage<WorkspaceReadiness> workspaceReadiness(SessionRef ref) {
        requireOpen();
        Objects.requireNonNull(ref, "ref");
        var unknown = new WorkspaceReadiness(ref, WorkspaceReadinessState.UNKNOWN);
        try {
            var projection = catalog.requireCreationProjection(ref);
            return new WorkspaceResourceCreation(assembly.access()).verify(projection.lookup(), ref)
                    .thenApply(creation -> {
                        requireOpen();
                        if (!creation.receiptDigest().equals(projection.receiptDigest()))
                            throw new IllegalStateException("product.original-receipt-mismatch");
                        var preparation = catalog.workspacePreparation(ref);
                        if (preparation.isEmpty()) {
                            if (WorkspacePreparationQueue.waiting(assembly.catalog(), ref, creation.receiptDigest())) {
                                assembly.resources().requireQueueRead(ref);
                                return new WorkspaceReadiness(ref, WorkspaceReadinessState.WAITING_FOR_CAPACITY);
                            }
                            return new WorkspaceReadiness(ref, WorkspaceReadinessState.NOT_READY);
                        }
                        var committed = assembly.catalog().readCommittedResourcePlan(ProductSessionIdentity.alias(ref), creation);
                        // This callback may recover the original plan, so it must remain outside resource control.
                        assembly.resources().requireSubmit(ref);
                        if (preparation.orElseThrow() == ProductSessionCatalog.WorkspacePreparation.READY)
                            return new WorkspaceReadiness(ref, WorkspaceReadinessState.READY);
                        final Optional<WorkspacePreparationFailure> failure;
                        try {
                            failure = WorkspaceResourceExecution.readPreparationFailure(assembly.catalog(), committed,
                                    preparation.orElseThrow());
                        } catch (java.io.IOException unavailable) {
                            return unknown;
                        }
                        // Recheck current disclosure permission after the locked read, without nesting its locks.
                        if (failure.isPresent()) assembly.resources().requireSubmit(ref);
                        return new WorkspaceReadiness(ref, WorkspaceReadinessState.NOT_READY, failure);
                    }).exceptionally(failure -> unknown);
        } catch (RuntimeException unavailable) {
            return CompletableFuture.completedFuture(unknown);
        }
    }

    /** A new submission requires the original resource binding, READY and current permission before any outbox send. */
    public CompletionStage<Exchange<CommandReceipt.TurnAccepted>> submit(SessionRef ref, SubmitRequest request,
            CommandKey key) {
        requireOpen();
        Objects.requireNonNull(request, "request");
        catalog.requireProjection(ref);
        var lookup = CommandLookupRef.of(ref.scope(), key);
        var input = submitInput(ref, request);
        if (catalog.find(lookup, Optional.of(ref)).isPresent()) {
            var original = catalog.prepare(lookup, Optional.of(ref), CommandReceipt.Kind.SUBMIT, input);
            return reconcile(original, CommandReceipt.TurnAccepted.class, () -> withSession(ref, handle -> handle.command(key)));
        }
        return requireSubmitResources(ref).thenCompose(ignored -> {
                    var intent = catalog.prepare(lookup, Optional.of(ref), CommandReceipt.Kind.SUBMIT, input);
                    return intent.first()
                            ? dispatch(intent, () -> withSession(ref, handle -> handle.submit(request, key)))
                            : reconcile(intent, CommandReceipt.TurnAccepted.class, () -> withSession(ref, handle -> handle.command(key)));
                });
    }

    /** Explicitly retains and reoffers the caller's original creation after a current original-key lookup. */
    public CompletionStage<Exchange<CommandReceipt.SessionCreated>> retryOriginalCreate(ParentScopeRef scope,
            CreateSessionRequest request, CommandKey key) {
        requireOpen();
        Objects.requireNonNull(request, "request");
        var lookup = CommandLookupRef.of(scope.value(), key);
        var intent = catalog.retainOriginal(lookup, Optional.empty(), CommandReceipt.Kind.CREATE_SESSION,
                createInput(scope, request));
        return retryOriginal(intent, CommandReceipt.SessionCreated.class,
                () -> assembly.access().creationCommand(lookup), () -> {
                    assembly.requireRelease(request);
                    return dispatch(intent, () -> assembly.access().createSession(scope, request, key));
                });
    }

    /** Retains the exact original fork source, selection, target options and parent command key. */
    public CompletionStage<Exchange<CommandReceipt.SessionForked>> retryOriginalFork(ParentScopeRef scope,
            ForkSessionRequest request, CommandKey key) {
        requireOpen();
        Objects.requireNonNull(request, "request");
        var lookup = CommandLookupRef.of(scope.value(), key);
        var intent = catalog.retainOriginal(lookup, Optional.empty(), CommandReceipt.Kind.FORK_SESSION,
                new CommandIntentInput.ForkSession(scope.value(), assembly.actor(), request, Optional.empty()));
        return retryOriginal(intent, CommandReceipt.SessionForked.class,
                () -> assembly.access().creationCommand(lookup), () -> {
                    assembly.requireRelease(request.target());
                    catalog.requireProjection(request.source());
                    return dispatch(intent, () -> assembly.access().forkSession(scope, request, key));
                });
    }

    /** Retains the caller's original submit before lookup; current resource gates apply only to an explicit resend. */
    public CompletionStage<Exchange<CommandReceipt.TurnAccepted>> retryOriginalSubmit(SessionRef ref,
            SubmitRequest request, CommandKey key) {
        requireOpen();
        Objects.requireNonNull(request, "request");
        var lookup = CommandLookupRef.of(ref.scope(), key);
        var intent = catalog.retainOriginal(lookup, Optional.of(ref), CommandReceipt.Kind.SUBMIT, submitInput(ref, request));
        return retryOriginal(intent, CommandReceipt.TurnAccepted.class,
                () -> withSession(ref, handle -> handle.command(key)),
                () -> requireSubmitResources(ref).thenCompose(ignored ->
                        dispatch(intent, () -> withSession(ref, handle -> handle.submit(request, key)))));
    }

    /** Requests original Turn cancellation; acceptance does not prove adoption or physical writer exit. */
    public CompletionStage<Exchange<CommandReceipt.TurnTargeted>> cancelTurn(TurnRef target, CommandKey key) {
        requireOpen();
        Objects.requireNonNull(target, "target");
        SessionRef session = target.sessionRef();
        catalog.requireProjection(session);
        var lookup = CommandLookupRef.of(session.scope(), key);
        var intent = catalog.prepare(lookup, Optional.of(session), CommandReceipt.Kind.CANCEL_TURN,
                new CommandIntentInput.CancelTurn(target, assembly.actor(), Optional.empty()));
        return intent.first()
                ? dispatch(intent, () -> withSession(session, handle -> handle.cancelTurn(target, key)))
                : reconcile(intent, CommandReceipt.TurnTargeted.class,
                        () -> withSession(session, handle -> handle.command(key)));
    }

    /** Adds one original cause; only pauseState observes whether execution has reached a safe boundary. */
    public CompletionStage<Exchange<CommandReceipt.PauseCauseTargeted>> pauseTurn(
            TurnRef target, PauseTurnRequest request, CommandKey key) {
        return pauseControl(target, key, CommandReceipt.Kind.PAUSE_TURN,
                new CommandIntentInput.PauseTurn(target, assembly.actor(), request, Optional.empty()),
                handle -> handle.pauseTurn(target, request, key), false);
    }

    /** Releases one exact cause without implicitly releasing another actor's pause or a system block. */
    public CompletionStage<Exchange<CommandReceipt.PauseCauseTargeted>> resumeTurn(
            TurnRef target, ResumeTurnRequest request, CommandKey key) {
        return pauseControl(target, key, CommandReceipt.Kind.RESUME_TURN,
                new CommandIntentInput.ResumeTurn(target, assembly.actor(), request, Optional.empty()),
                handle -> handle.resumeTurn(target, request, key), false);
    }

    public CompletionStage<Exchange<CommandReceipt.PauseCauseTargeted>> retryOriginalPauseTurn(
            TurnRef target, PauseTurnRequest request, CommandKey key) {
        return pauseControl(target, key, CommandReceipt.Kind.PAUSE_TURN,
                new CommandIntentInput.PauseTurn(target, assembly.actor(), request, Optional.empty()),
                handle -> handle.pauseTurn(target, request, key), true);
    }

    public CompletionStage<Exchange<CommandReceipt.PauseCauseTargeted>> retryOriginalResumeTurn(
            TurnRef target, ResumeTurnRequest request, CommandKey key) {
        return pauseControl(target, key, CommandReceipt.Kind.RESUME_TURN,
                new CommandIntentInput.ResumeTurn(target, assembly.actor(), request, Optional.empty()),
                handle -> handle.resumeTurn(target, request, key), true);
    }

    private CompletionStage<Exchange<CommandReceipt.PauseCauseTargeted>> pauseControl(TurnRef target,
            CommandKey key, CommandReceipt.Kind kind, CommandIntentInput input,
            Function<SessionHandle, CompletionStage<CommandReply<CommandReceipt.PauseCauseTargeted>>> send,
            boolean retry) {
        requireOpen();
        SessionRef session = target.sessionRef();
        catalog.requireProjection(session);
        var lookup = CommandLookupRef.of(session.scope(), key);
        var intent = retry ? catalog.retainOriginal(lookup, Optional.of(session), kind, input)
                : catalog.prepare(lookup, Optional.of(session), kind, input);
        Supplier<CompletionStage<CommandLookup>> read = () -> withSession(session, handle -> handle.command(key));
        if (retry) return retryOriginal(intent, CommandReceipt.PauseCauseTargeted.class, read,
                () -> dispatch(intent, () -> withSession(session, send)));
        return intent.first() ? dispatch(intent, () -> withSession(session, send))
                : reconcile(intent, CommandReceipt.PauseCauseTargeted.class, read);
    }

    /** Forwards only the original interaction revision and decision to its authority. */
    public CompletionStage<Exchange<CommandReceipt.InteractionTargeted>> respond(InteractionRef target,
            RespondRequest request, CommandKey key) {
        requireOpen();
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(request, "request");
        SessionRef session = target.turnRef().sessionRef();
        catalog.requireProjection(session);
        var lookup = CommandLookupRef.of(session.scope(), key);
        var intent = catalog.prepare(lookup, Optional.of(session), CommandReceipt.Kind.RESPOND,
                respondInput(target, request));
        return intent.first()
                ? dispatch(intent, () -> withSession(session, handle -> handle.respond(target, request, key)))
                : reconcile(intent, CommandReceipt.InteractionTargeted.class,
                        () -> withSession(session, handle -> handle.command(key)));
    }

    /** Explicitly reoffers an exact retained cancellation; lookup still precedes current command admission. */
    public CompletionStage<Exchange<CommandReceipt.TurnTargeted>> retryOriginalCancelTurn(TurnRef target,
            CommandKey key) {
        requireOpen();
        Objects.requireNonNull(target, "target");
        SessionRef session = target.sessionRef();
        var intent = catalog.retainOriginal(CommandLookupRef.of(session.scope(), key), Optional.of(session),
                CommandReceipt.Kind.CANCEL_TURN,
                new CommandIntentInput.CancelTurn(target, assembly.actor(), Optional.empty()));
        return retryOriginal(intent, CommandReceipt.TurnTargeted.class,
                () -> withSession(session, handle -> handle.command(key)),
                () -> dispatch(intent, () -> withSession(session, handle -> handle.cancelTurn(target, key))));
    }

    /** Reuses the retained revision, decision and PreparedCall; it cannot authorize a replacement proposal. */
    public CompletionStage<Exchange<CommandReceipt.InteractionTargeted>> retryOriginalRespond(InteractionRef target,
            RespondRequest request, CommandKey key) {
        requireOpen();
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(request, "request");
        SessionRef session = target.turnRef().sessionRef();
        var intent = catalog.retainOriginal(CommandLookupRef.of(session.scope(), key), Optional.of(session),
                CommandReceipt.Kind.RESPOND, respondInput(target, request));
        return retryOriginal(intent, CommandReceipt.InteractionTargeted.class,
                () -> withSession(session, handle -> handle.command(key)),
                () -> dispatch(intent, () -> withSession(session, handle -> handle.respond(target, request, key))));
    }

    private CommandIntentInput.Respond respondInput(InteractionRef target, RespondRequest request) {
        CommandIntentInput.Decision decision = request.decision() == RespondRequest.Decision.APPROVE
                ? new CommandIntentInput.Approve(request.preparedCallRef().orElseThrow())
                : new CommandIntentInput.Reject(request.reasonCode().orElseThrow());
        return new CommandIntentInput.Respond(target, assembly.actor(),
                new CommandIntentInput.RespondRequest(request.expectedRevision(), decision), Optional.empty());
    }

    /** The catalog supplies only the locator; current authority read supplies the original profile and receipt. */
    public CompletionStage<CommandLookup> creationReceipt(SessionRef ref) {
        requireOpen();
        var original = catalog.requireCreationProjection(ref);
        return assembly.access().creationCommand(original.lookup()).thenApply(lookup -> {
            if (lookup == null || !lookup.scope().equals(original.lookup().scope()))
                throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
            if (lookup.status() == CommandLookup.Status.FOUND) {
                var receipt = lookup.commandView().orElseThrow().receipt();
                SessionRef target = receipt.result() instanceof CommandReceipt.SessionCreated created ? created.sessionRef()
                        : receipt.result() instanceof CommandReceipt.SessionForked forked ? forked.sessionRef() : null;
                if (!ref.equals(target) || !CommandReceiptCodec.encode(receipt).digest().equals(original.receiptDigest()))
                    throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
            }
            return lookup;
        });
    }

    public CompletionStage<CommandLookup> command(SessionRef ref, CommandKey key) {
        return withSession(ref, handle -> handle.command(key));
    }
    public CompletionStage<TurnResponse> turn(TurnRef ref) {
        return withSession(ref.sessionRef(), handle -> handle.turn(ref));
    }
    public CompletionStage<TurnPauseResponse> pauseState(TurnRef ref) {
        return withSession(ref.sessionRef(), handle -> handle.pauseState(ref));
    }
    public CompletionStage<ModelProgressResponse> modelProgress(TurnRef ref) {
        return withSession(ref.sessionRef(), handle -> handle.modelProgress(ref));
    }
    public CompletionStage<SessionSnapshot> snapshot(SessionRef ref) {
        return withSession(ref, SessionHandle::snapshot);
    }
    public CompletionStage<OutputPage> outputs(OutputCursor cursor, PageReadLimits page) {
        return withSession(cursor.turnRef().sessionRef(), handle -> handle.outputs(cursor, page));
    }
    public CompletionStage<PublicContent> content(SessionRef session, PublicMaterialRef ref, ContentReadOptions options) {
        return withSession(session, handle -> handle.content(ref, options));
    }
    public CompletionStage<InteractionResponse> interaction(InteractionRef ref) {
        return withSession(ref.turnRef().sessionRef(), handle -> handle.interaction(ref));
    }

    private CommandIntentInput.CreateSession createInput(ParentScopeRef scope, CreateSessionRequest request) {
        return new CommandIntentInput.CreateSession(scope.value(), assembly.actor(),
                new CommandIntentInput.CreateRequest(request.releaseRef(), request.requiredGuarantees().map(values -> values.stream()
                        .map(value -> new CommandIntentInput.RequiredGuarantee(value.id(), value.version())).toList()),
                        request.requestedLimits().map(value -> new CommandIntentInput.RequestedLimits(value.maxAcceptedTurns(),
                                value.maxQueuedTurns(), value.maxInputBytesPerCommand()))), Optional.empty());
    }

    private CommandIntentInput.Submit submitInput(SessionRef ref, SubmitRequest request) {
        var history = request.history().<CommandIntentInput.History>map(value ->
                value.kind() == SubmitRequest.History.Kind.SERIAL_COMMITTED_AT_START
                        ? new CommandIntentInput.SerialCommittedAtStart()
                        : new CommandIntentInput.ExactCommittedHead(value.head().orElseThrow()));
        var raw = new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(), request.metadata()),
                history, request.expectedConfigRevision(), request.deadline(), request.memory(), request.context());
        return new CommandIntentInput.Submit(ref, assembly.actor(), raw, Optional.empty());
    }

    private CompletionStage<Void> requireSubmitResources(SessionRef ref) {
        catalog.requireReady(ref);
        return new WorkspaceResourceCreation(assembly.access()).recover(assembly.catalog(), ProductSessionIdentity.alias(ref))
                .thenApply(committed -> {
                    requireOpen();
                    if (!committed.creation().session().equals(ref)) throw new IllegalStateException("product.session-reference-mismatch");
                    catalog.requireReady(ref);
                    assembly.resources().requireSubmit(ref);
                    return null;
                });
    }

    private <R extends CommandReceipt.Result> CompletionStage<Exchange<R>> retryOriginal(
            ProductSessionCatalog.Intent intent, Class<R> type, Supplier<CompletionStage<CommandLookup>> read,
            Supplier<CompletionStage<Exchange<R>>> sendOriginal) {
        final CompletionStage<CommandLookup> observation;
        try { observation = Objects.requireNonNull(read.get(), "originalLookup"); }
        catch (RuntimeException failure) {
            return CompletableFuture.completedFuture(unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT));
        }
        CompletionStage<CompletionStage<Exchange<R>>> continuation = observation.handle((lookup, failure) -> {
            if (failure != null)
                return CompletableFuture.completedFuture(unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT));
            if (lookup == null || !lookup.scope().equals(intent.lookup().scope()))
                return CompletableFuture.completedFuture(unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY));
            if (lookup.status() == CommandLookup.Status.FOUND) {
                try {
                    return CompletableFuture.completedFuture(finish(intent,
                            CommandReply.Accepted.of(intent.lookup(), lookup.commandView().orElseThrow().receipt(), type)));
                } catch (RuntimeException invalid) {
                    return CompletableFuture.completedFuture(unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY));
                }
            }
            // Coverage belongs to this read cut; it does not prove permanent absence or authorize resend.
            // Only this explicit operation reoffers the retained original intent under its original key.
            try {
                requireOpen();
                return sendOriginal.get();
            } catch (RuntimeException denied) {
                return CompletableFuture.failedFuture(denied);
            }
        });
        return continuation.thenCompose(Function.identity());
    }

    private <R extends CommandReceipt.Result> CompletionStage<Exchange<R>> dispatch(ProductSessionCatalog.Intent intent,
            Supplier<CompletionStage<CommandReply<R>>> send) {
        try {
            return send.get().handle((reply, failure) -> failure == null ? finish(intent, reply)
                    : unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT));
        } catch (RuntimeException failure) {
            return CompletableFuture.completedFuture(unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT));
        }
    }

    private <R extends CommandReceipt.Result> CompletionStage<Exchange<R>> reconcile(ProductSessionCatalog.Intent intent,
            Class<R> type, Supplier<CompletionStage<CommandLookup>> read) {
        try {
            return read.get().handle((lookup, failure) -> {
                if (failure != null) return unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT);
                if (lookup == null || !lookup.scope().equals(intent.lookup().scope()))
                    return unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY);
                if (lookup.status() == CommandLookup.Status.ABSENT_AT_READ)
                    return unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDETERMINED);
                try {
                    return finish(intent, CommandReply.Accepted.of(intent.lookup(), lookup.commandView().orElseThrow().receipt(), type));
                } catch (RuntimeException invalid) {
                    return unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY);
                }
            });
        } catch (RuntimeException failure) {
            return CompletableFuture.completedFuture(unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT));
        }
    }

    private <R extends CommandReceipt.Result> Exchange<R> finish(ProductSessionCatalog.Intent intent, CommandReply<R> reply) {
        if (reply == null || !reply.lookupRef().equals(intent.lookup()))
            return unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY);
        if (reply instanceof CommandReply.Accepted<R> accepted) {
            try { catalog.requireReceipt(intent, accepted.receipt()); }
            catch (RuntimeException invalid) { return unconfirmed(intent, CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY); }
            try { catalog.accepted(intent, accepted.receipt()); }
            catch (RuntimeException projectionFailure) {
                return new Exchange<>(reply, Optional.of("product.client-projection-unavailable"));
            }
            try { assembly.creationAccepted(intent.lookup(), accepted.receipt()); }
            catch (RuntimeException resourceSchedulingFailure) {
                // Accepted and its retained projection are already authoritative. Resource readiness is separate.
                return new Exchange<>(reply, Optional.of("product.workspace-preparation-unavailable"));
            }
        }
        return new Exchange<>(reply, Optional.empty());
    }

    private static <R extends CommandReceipt.Result> Exchange<R> unconfirmed(ProductSessionCatalog.Intent intent,
            CommandReply.AcceptanceUnconfirmed.Reason reason) {
        return new Exchange<>(CommandReply.AcceptanceUnconfirmed.of(intent.lookup(), reason, Optional.empty()), Optional.empty());
    }

    private <T> CompletionStage<T> withSession(SessionRef ref, Function<SessionHandle, CompletionStage<T>> read) {
        requireOpen();
        catalog.requireProjection(ref);
        SessionHandle handle = assembly.access().session(ref);
        try {
            if (!handle.ref().equals(ref)) throw new IllegalStateException("product.session-reference-mismatch");
            // Keep the cleanup stage private so caller cancellation cannot suppress detach.
            return read.apply(handle).whenComplete((value, failure) -> detach(handle))
                    .thenApply(Function.identity());
        } catch (RuntimeException failure) {
            detach(handle);
            throw failure;
        }
    }

    private static void detach(SessionHandle handle) {
        // Local detach errors cannot rewrite an already observed authority result or cancel admitted work.
        try { handle.close(); } catch (RuntimeException ignored) { }
    }
    private void requireOpen() { if (closed.get()) throw new IllegalStateException("product.session-service-closed"); }
    /** Stops new local calls; does not close the borrowed AgentClient or cancel Session work. */
    @Override public void close() { closed.set(true); }
}
