package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;

import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.*;
import io.github.ohyusu.longo.protocol.decode.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.concurrent.CompletableFuture;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Trusted, original-Session-only Product Host. Borrows the configured authority and catalog;
 * closing the protocol facade never cancels a Turn or closes the authority. @hidden
 */
public final class ProductSessionCodeHost implements CodeProductHost, CodeSessionAuthority {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final ProductSessionAssembly assembly;
    private final ProductSessionService service;
    private final Optional<ManagedSessionWorkspaceService> workspace;

    public ProductSessionCodeHost(ProductSessionAssembly assembly) {
        this(assembly,null);
    }
    ProductSessionCodeHost(ProductSessionAssembly assembly,ManagedSessionWorkspaceService workspace) {
        this.assembly = Objects.requireNonNull(assembly, "assembly");
        this.service = new ProductSessionService(assembly);
        this.workspace=Optional.ofNullable(workspace);
    }

    @Override public Optional<CodeSessionAuthority> sessionAuthority() { return Optional.of(this); }
    @Override public boolean supportsRunInputControls() { return false; }
    @Override public CodeTask open(CodeTaskRequest request) {
        throw new IllegalStateException("Original Session authority requires session/create and session/submit");
    }
    @Override public void close() { service.close(); }
    @Override public AppSessionProtocol.SessionAuthorityInfo information() {
        Map<String, Object> request = assembly.defaultCreationRequest().releaseRef()
                .<Map<String, Object>>map(release -> Map.of("releaseRef", release)).orElseGet(Map::of);
        return new AppSessionProtocol.SessionAuthorityInfo(true, assembly.mode().name(), "cfa.command-intent/1", request);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> creationScope() {
        return read(() -> service.creationScope(), SessionObservationCodec::encode);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionCommandResult> create(AppSessionProtocol.SessionCreateParams params) {
        var input = (CommandIntentInput.CreateSession) decode(params.intentVersion(), params.request(),
                new CommandReadContext.Create(params.parentScope(), assembly.actor(), Optional.empty()));
        var r = input.request();
        var request = CreateSessionRequest.of(r.releaseRef(), r.requiredGuarantees().map(values -> values.stream()
                .map(g -> GuaranteeRef.of(g.id(), g.version())).toList()), r.requestedLimits().map(l ->
                CreateSessionRequest.Limits.of(l.maxAcceptedTurns(), l.maxQueuedTurns(), l.maxInputBytesPerCommand())));
        var scope = ParentScopeRef.of(params.parentScope()); var key = CommandKey.of(params.commandKey());
        return (params.retryOriginal() ? service.retryOriginalCreate(scope, request, key) : service.create(scope, request, key))
                .thenApply(ProductSessionCodeHost::reply);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionCommandResult> submit(AppSessionProtocol.SessionSubmitParams params) {
        var ref = SessionRef.of(params.scope(), params.sessionId());
        var r = ((CommandIntentInput.Submit) decode(params.intentVersion(), params.request(),
                new CommandReadContext.Submit(ref, assembly.actor(), Optional.empty()))).request();
        var request = SubmitRequest.of(r.input().content(), r.input().metadata(), r.history().map(value ->
                value instanceof CommandIntentInput.ExactCommittedHead exact ? SubmitRequest.History.exactCommittedHead(exact.head())
                        : SubmitRequest.History.serialCommittedAtStart()), r.expectedConfigRevision(), r.deadline());
        if (r.memory().isPresent()) request = request.withMemory(r.memory().orElseThrow());
        if (r.context().isPresent()) request = request.withContext(r.context().orElseThrow());
        var key = CommandKey.of(params.commandKey());
        return (params.retryOriginal() ? service.retryOriginalSubmit(ref, request, key) : service.submit(ref, request, key))
                .thenApply(ProductSessionCodeHost::reply);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionCommandResult> cancel(AppSessionProtocol.TurnCancelParams params) {
        var ref = turn(params.scope(), params.sessionId(), params.turnId());
        decode(params.intentVersion(), Map.of(), new CommandReadContext.Cancel(ref, assembly.actor(), Optional.empty()));
        var key = CommandKey.of(params.commandKey());
        return (params.retryOriginal() ? service.retryOriginalCancelTurn(ref, key) : service.cancelTurn(ref, key))
                .thenApply(ProductSessionCodeHost::reply);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionCommandResult> pause(AppSessionProtocol.TurnPauseParams params) {
        var ref = turn(params.scope(), params.sessionId(), params.turnId());
        var request = ((CommandIntentInput.PauseTurn) decode(params.intentVersion(), params.request(),
                new CommandReadContext.PauseTurn(ref, assembly.actor(), Optional.empty()))).request();
        var key = CommandKey.of(params.commandKey());
        return (params.retryOriginal() ? service.retryOriginalPauseTurn(ref, request, key) : service.pauseTurn(ref, request, key))
                .thenApply(ProductSessionCodeHost::reply);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionCommandResult> resume(AppSessionProtocol.TurnResumeParams params) {
        var ref = turn(params.scope(), params.sessionId(), params.turnId());
        var request = ((CommandIntentInput.ResumeTurn) decode(params.intentVersion(), params.request(),
                new CommandReadContext.ResumeTurn(ref, assembly.actor(), Optional.empty()))).request();
        var key = CommandKey.of(params.commandKey());
        return (params.retryOriginal() ? service.retryOriginalResumeTurn(ref, request, key) : service.resumeTurn(ref, request, key))
                .thenApply(ProductSessionCodeHost::reply);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> pauseState(AppSessionProtocol.TurnTargetParams p) {
        return read(() -> service.pauseState(turn(p.scope(), p.sessionId(), p.turnId())), SessionObservationCodec::encode);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionCommandResult> respond(AppSessionProtocol.InteractionRespondParams params) {
        var ref = InteractionRef.of(turn(params.scope(), params.sessionId(), params.turnId()), params.interactionId());
        var r = ((CommandIntentInput.Respond) decode(params.intentVersion(), params.request(),
                new CommandReadContext.Respond(ref, assembly.actor(), Optional.empty()))).request();
        var request = r.decision() instanceof CommandIntentInput.Approve approve
                ? RespondRequest.approve(r.expectedRevision(), approve.preparedCallRef())
                : RespondRequest.reject(r.expectedRevision(), ((CommandIntentInput.Reject) r.decision()).reasonCode());
        var key = CommandKey.of(params.commandKey());
        return (params.retryOriginal() ? service.retryOriginalRespond(ref, request, key) : service.respond(ref, request, key))
                .thenApply(ProductSessionCodeHost::reply);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> creationCommand(AppSessionProtocol.SessionCreationLookupParams p) {
        return read(() -> service.creationCommand(CommandLookupRef.of(p.parentScope(), CommandKey.of(p.commandKey()))), SessionObservationCodec::encode);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> creationReceipt(AppSessionProtocol.SessionTargetParams p) {
        return read(() -> service.creationReceipt(SessionRef.of(p.scope(), p.sessionId())), SessionObservationCodec::encode);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> command(AppSessionProtocol.SessionCommandLookupParams p) {
        return read(() -> service.command(SessionRef.of(p.scope(), p.sessionId()), CommandKey.of(p.commandKey())), SessionObservationCodec::encode);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionWorkspaceReadinessResult> workspaceReadiness(AppSessionProtocol.SessionTargetParams p) {
        var ref = SessionRef.of(p.scope(), p.sessionId());
        return service.workspaceReadiness(ref).thenApply(value -> {
            if (!value.sessionRef().equals(ref)) throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
            return new AppSessionProtocol.SessionWorkspaceReadinessResult(ref.scope(), ref.sessionId(),
                    AppSessionProtocol.SessionWorkspaceReadinessState.valueOf(value.state().name()),
                    value.preparationFailure().stream().map(failure -> new AppSessionProtocol.SessionWorkspacePreparationFailure(
                            failure.operationId().toString(), failure.attemptId().toString(),
                            AppSessionProtocol.SessionWorkspacePreparationFailureReason.valueOf(failure.reasonCode().name()))).toList());
        });
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> snapshot(AppSessionProtocol.SessionTargetParams p) {
        return read(() -> service.snapshot(SessionRef.of(p.scope(), p.sessionId())), SessionObservationCodec::encode);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> turn(AppSessionProtocol.TurnTargetParams p) {
        return read(() -> service.turn(turn(p.scope(), p.sessionId(), p.turnId())), SessionObservationCodec::encode);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> modelProgress(AppSessionProtocol.TurnTargetParams p) {
        return read(() -> service.modelProgress(turn(p.scope(), p.sessionId(), p.turnId())), SessionObservationCodec::encode);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> interaction(AppSessionProtocol.InteractionTargetParams p) {
        return read(() -> service.interaction(InteractionRef.of(turn(p.scope(), p.sessionId(), p.turnId()), p.interactionId())), SessionObservationCodec::encode);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> preparedView(AppSessionProtocol.InteractionPreparedViewParams p) {
        var ref = InteractionRef.of(turn(p.scope(), p.sessionId(), p.turnId()), p.interactionId());
        return read(() -> service.interaction(ref).thenCompose(observation -> {
            var interaction = observation.interaction();
            if (!interaction.interactionRef().equals(ref) || interaction.revision() != Long.parseLong(p.expectedRevision())
                    || !interaction.preparedCallRef().equals(p.preparedCallRef())
                    || !interaction.preparedCallViewRef().equals(p.preparedCallViewRef()))
                throw new IllegalStateException("Original interaction changed; refresh before reviewing");
            var handle = assembly.access().session(ref.turnRef().sessionRef());
            try {
                if (!handle.ref().equals(ref.turnRef().sessionRef())) throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
                return handle.content(PublicMaterialRef.of(p.preparedCallViewRef(), PublicMaterialRef.Kind.PREPARED_CALL_VIEW),
                        ContentReadOptions.of(AppProtocolLimits.MAX_FRAME_BYTES - 1024)).thenApply(content -> {
                    if (!(content instanceof PublicContent.PreparedCall prepared)
                            || !prepared.reference().digest().equals(p.preparedCallViewRef()))
                        throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
                    var view = prepared.view();
                    if (!view.interactionRef().equals(ref) || view.interactionRevision() != interaction.revision()
                            || !view.preparedCallRef().equals(p.preparedCallRef())
                            || !view.approvalDeadline().equals(interaction.deadline()))
                        throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
                    var material = PublicContentCodec.preparedCallView(view);
                    if (!material.digest().equals(p.preparedCallViewRef()) || material.byteLength() > AppProtocolLimits.MAX_FRAME_BYTES - 1024)
                        throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
                    return material;
                }).whenComplete((value, failure) -> detach(handle));
            } catch (RuntimeException failure) { detach(handle); throw failure; }
        }), Function.identity());
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> outputs(AppSessionProtocol.SessionOutputsParams p) {
        var cursor = OutputCursor.first(ObservationReader.turn(JSON.writeValueAsBytes(p.originalTurn())));
        if (!p.previousPage().isEmpty()) cursor = cursor.next(ObservationReader.outputs(JSON.writeValueAsBytes(p.previousPage())))
                .orElseThrow(() -> new IllegalArgumentException("Original output page has no continuation"));
        var selected = cursor;
        return read(() -> service.outputs(selected, PageReadLimits.of(p.maxItems(), p.maxBytes())), SessionObservationCodec::encode);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionReadResult> content(AppSessionProtocol.SessionContentParams p) {
        var kind = switch (p.kind()) {
            case "MESSAGE" -> PublicMaterialRef.Kind.MESSAGE;
            case "TOOL_RESULT" -> PublicMaterialRef.Kind.TOOL_RESULT;
            case "ARTIFACT" -> PublicMaterialRef.Kind.ARTIFACT_DESCRIPTOR;
            default -> throw new IllegalArgumentException("Session output material kind");
        };
        var ref = PublicMaterialRef.of(p.contentRef(), kind, Long.parseLong(p.byteLength()));
        return read(() -> service.content(SessionRef.of(p.scope(), p.sessionId()), ref,
                ContentReadOptions.of(p.maxBytes())), value -> {
            if (!value.reference().digest().equals(ref.digest()) || value.reference().kind() != ref.kind())
                throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
            CanonicalMaterial material;
            if (value instanceof PublicContent.Message message) material = PublicContentCodec.messagePayload(message.content());
            else if (value instanceof PublicContent.ToolResult tool) material = PublicContentCodec.toolResultPayload(tool.payload());
            else if (value instanceof PublicContent.Artifact artifact) material = PublicContentCodec.artifactDescriptor(artifact.descriptor());
            else throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
            if (!material.digest().equals(ref.digest()) || material.byteLength() != ref.expectedByteLength().orElseThrow()
                    || material.byteLength() > p.maxBytes()) throw ReadFailure.of(ReadFailure.Reason.INVALID_REPLY);
            return material;
        });
    }
    @Override public CompletionStage<AppSessionProtocol.SessionWorkspaceReviewResult> workspaceReview(AppSessionProtocol.SessionTargetParams p){
        return workspace.orElseThrow(()->new UnsupportedOperationException("Original Session workspace review unavailable")).review(SessionRef.of(p.scope(),p.sessionId()));
    }
    @Override public CompletionStage<AppSessionProtocol.SessionDeliveryPreviewResult> deliveryPreview(AppSessionProtocol.SessionDeliveryPreviewParams p){
        return workspace.orElseThrow(()->new UnsupportedOperationException("Original Session delivery unavailable")).preview(p);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionDeliveryCommitResult> deliveryCommit(AppSessionProtocol.SessionDeliveryCommitParams p){
        return workspace.orElseThrow(()->new UnsupportedOperationException("Original Session delivery unavailable")).commit(p,false);
    }
    @Override public CompletionStage<AppSessionProtocol.SessionDeliveryCommitResult> deliveryReconcile(AppSessionProtocol.SessionDeliveryCommitParams p){
        return workspace.orElseThrow(()->new UnsupportedOperationException("Original Session delivery unavailable")).commit(p,true);
    }
    private static void detach(SessionHandle handle) { try { handle.close(); } catch (RuntimeException ignored) { } }
    private static TurnRef turn(String scope, String session, String turn) { return TurnRef.of(SessionRef.of(scope, session), turn); }
    private static CommandIntentInput decode(String version, Map<String, Object> request, CommandReadContext context) {
        try {
            return SelectedCommandReader.forVersion(version)
                    .read(StrictJsonReader.read(JSON.writeValueAsBytes(request), AppProtocolLimits.MAX_FRAME_BYTES), context).input();
        } catch (CommandReadException invalid) {
            throw new IllegalArgumentException("Invalid original Session command: " + invalid.reason());
        }
    }
    private static <T> CompletionStage<AppSessionProtocol.SessionReadResult> read(Supplier<CompletionStage<T>> source, Function<T, CanonicalMaterial> encode) {
        CompletionStage<T> stage;
        try { stage = source.get(); } catch (RuntimeException failure) { stage = CompletableFuture.failedFuture(failure); }
        return stage.handle((value, failure) -> {
            if (failure == null) return new AppSessionProtocol.SessionReadResult(object(encode.apply(value)));
            Throwable cause = failure;
            while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
            if (cause instanceof ReadFailure read && read.errorDeclaration().isPresent())
                return new AppSessionProtocol.SessionReadResult(object(SessionObservationCodec.encode(read.errorDeclaration().orElseThrow())));
            throw new CompletionException(cause);
        });
    }
    private static AppSessionProtocol.SessionCommandResult reply(ProductSessionService.Exchange<?> exchange) {
        var command = exchange.command(); var lookup = command.lookupRef();
        var disposition = AppSessionProtocol.SessionCommandDisposition.ACCEPTANCE_UNCONFIRMED;
        Map<String, Object> declaration = Map.of(); String reason = "";
        if (command instanceof CommandReply.Accepted<?> accepted) {
            disposition = AppSessionProtocol.SessionCommandDisposition.ACCEPTED;
            declaration = object(CommandReceiptCodec.encodeAccepted(accepted.receipt()));
        } else if (command instanceof CommandReply.Rejected<?> rejected) {
            disposition = AppSessionProtocol.SessionCommandDisposition.REJECTED;
            declaration = object(SessionObservationCodec.encode(rejected.error()));
        } else if (command instanceof CommandReply.AcceptanceUnconfirmed<?> unconfirmed) {
            reason = unconfirmed.reason().name();
            declaration = unconfirmed.errorDeclaration().map(error -> object(SessionObservationCodec.encode(error))).orElseGet(Map::of);
        }
        return new AppSessionProtocol.SessionCommandResult(disposition, lookup.scope(), lookup.key().value(), declaration, reason,
                exchange.projectionFailure().orElse(""));
    }
    private static Map<String, Object> object(CanonicalMaterial material) { return JSON.readValue(material.bytes(), OBJECT); }
}
