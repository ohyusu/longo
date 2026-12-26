package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.model.projection.ToolResultFactProjection;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.core.diagnostics.DiagnosticValues;
import io.github.ohyusu.longo.core.model.ModelAttemptUsage;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.util.function.Consumer;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.core.interpreter.*;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import io.github.ohyusu.longo.harness.context.*;
import io.github.ohyusu.longo.harness.step.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

/** Context facts owned by the original Session command lock; no journal driver or scheduler. */
final class LocalContextOperations {
    private final AgentSession session;
    private final ContextOptions options;
    private final ContextLimits limits;
    private final Map<CommandRef, Work> work = new LinkedHashMap<>();
    private long contextRevision;
    private long retainedBytes;

    LocalContextOperations(AgentSession session, ContextOptions options) {
        this.session = session; this.options = options; this.limits = options.limits();
    }

    ContextStateResponse state() {
        synchronized (session.lock) {
            return new ContextStateResponse(session.publicRef, session.views.readCut(), contextRevision, session.historyHead);
        }
    }

    CommandReceipt prepare(ContextPreparationRequest request, String key,
            CommandIntentInput.IntentActor actor, Runnable prepareAuthority, Runnable useAuthority, Runnable memoryAuthority) {
        // Auxiliary work retains the original fork fence for dispatch, response and later lineage checks.
        Runnable sourceUseAuthority = () -> {
            useAuthority.run();
            if (session.forkOrigin != null) session.forkOrigin.requireCurrent();
        };
        var intent = CommandIntentCodec.encode(new CommandIntentInput.PrepareContext(session.publicRef, actor, request, Optional.empty()));
        Work admitted;
        synchronized (session.lock) {
            prepareAuthority.run();
            var previous = session.previous(CommandKeys.require(key), intent.digest());
            if (previous != null) return previous.original;
            open();
            if (!request.originTurn().sessionRef().equals(session.publicRef)) throw reject("NOT_FOUND");
            if (request.expectedContextRevision() != contextRevision || request.expectedHistoryHead() != session.historyHead)
                throw reject("PRECONDITION_FAILED");
            var origin = session.turns.get(request.originTurn().turnId());
            if (origin == null || origin.modelCalls == null || origin.contextPrepared == null || origin.currentStep == null
                    || origin.status.terminal() || origin.modelCalls.snapshot().admissionClosed()) throw reject("TARGET_NOT_ACTIONABLE");
            if (work.size() >= limits.maxPreparations() || work.values().stream().filter(Work::pending).count() >= limits.maxPendingPreparations())
                throw new SessionCapacityException();
            Instant deadline = origin.modelCalls.deadline();
            if (request.deadline().filter(value -> value.isBefore(origin.modelCalls.deadline())).isPresent()) deadline = request.deadline().orElseThrow();
            deadline = deadline.truncatedTo(ChronoUnit.MICROS);
            if (!session.now().isBefore(deadline)) throw reject("TARGET_NOT_ACTIONABLE");
            var policyContext = new ContextOptions.PolicyContext(session.publicRef, actor, request);
            ContextOptions.SummaryPolicy summaryPolicy = null;
            ContextOptions.RetrievalPolicy retrievalPolicy = null;
            if (request instanceof ContextPreparationRequest.Summary summary) {
                if (summary.maxSummaryCharacters() > limits.maxSummaryCharacters()) throw reject("PRECONDITION_FAILED");
                summaryPolicy = options.summaries().stream().filter(p -> p.id().equals(request.policyId())).findFirst().orElseThrow(() -> reject("REQUIRED_GUARANTEE_UNSUPPORTED"));
                if (!summaryPolicy.allowed().test(policyContext)) throw reject("FORBIDDEN");
            } else {
                var retrieval = (ContextPreparationRequest.Retrieval) request;
                if (retrieval.maxItems() > limits.maxRetrievalItems() || retrieval.query().length() > limits.maxQueryCharacters()) throw reject("PRECONDITION_FAILED");
                retrievalPolicy = options.retrievals().stream().filter(p -> p.id().equals(request.policyId())).findFirst().orElseThrow(() -> reject("REQUIRED_GUARANTEE_UNSUPPORTED"));
                if (!retrievalPolicy.allowed().test(policyContext)) throw reject("FORBIDDEN");
            }
            sourceUseAuthority.run();
            var prepared = origin.contextPrepared;
            var closure = LocalContextLineage.fromEvidence(session, prepared.evidence());
            var dependencies = dependencies(closure.operations());
            requireSources(closure.claims(), dependencies, memoryAuthority, sourceUseAuthority);
            var prefix = List.copyOf(prepared.context().conversation());
            if (prefix.size() > limits.maxSourceItems()) throw reject("REQUEST_TOO_LARGE");
            var canonicalPrefix = summaryPolicy == null ? List.<AgentMessage>of() : canonicalSourcePrefix(prepared);
            TurnId callId = summaryPolicy == null ? null : TurnId.of("context_" + UUID.randomUUID());
            var receipt = session.original(CommandReceipt.Kind.PREPARE_CONTEXT,
                    new CommandReceipt.ContextWorkAccepted(request.kind(), request.originTurn(),
                            origin.modelCalls.runId(), Optional.ofNullable(callId), contextRevision, session.historyHead), intent);
            admitted = new Work(receipt, request, origin, deadline, policyContext, summaryPolicy, retrievalPolicy,
                    prefix, canonicalPrefix, closure, dependencies, sourceUseAuthority, memoryAuthority);
            var source = InternalMaterialCodec.encode(Map.of("schema", "cfa.context-source/1", "operation", MemoryCodec.command(receipt.commandRef()),
                    "policyId", request.policyId(), "generation", summaryPolicy != null ? summaryPolicy.generation() : retrievalPolicy.generation(),
                    "sourceMessages", prefix.stream().map(SourceMessageDigests::messageDigest).toList(),
                    "sourceRoots", closure.rootMaterialRefs(), "contextRevision", Long.toString(contextRevision)), 4_194_304);
            admitted.sourceManifest = source;
            if (summaryPolicy != null) {
                admitted.model = origin.currentStep.agent().model();
                if (!(admitted.model instanceof ModelAttemptEvidence evidence)
                        || evidence.policy().maxAttempts() > limits.maxModelAttemptsPerPreparation()) throw reject("REQUIRED_GUARANTEE_UNSUPPORTED");
                admitted.modelEvidence = evidence;
                admitted.modelRequest = summaryRequest(admitted);
                var originalContext = new ModelCallContext(origin.modelCalls.runId(), callId, origin.modelCalls.deadline(),
                        () -> admitted.cancelled, Optional.empty(), origin.modelCalls.limits());
                try { evidence.physicalAttempts(admitted.modelRequest, originalContext); }
                catch (UnsupportedOperationException unsupported) { throw reject("REQUIRED_GUARANTEE_UNSUPPORTED"); }
            }
            var sourceEvidence = InternalMaterialCodec.encode(prepared.evidence().fields(), 4_194_304);
            long sourceBytes = preparationBytes(List.of(sourceEvidence, source));
            // The owner lock prevents an external boundary from passing its source gate before this receipt exists.
            if (summaryPolicy != null) {
                try { admitted.call = origin.modelCalls.submit(callId, admitted.model, admitted.modelRequest, Optional.empty(), new SummaryAuthority(admitted), ignored -> {}); }
                catch (RuntimeException unavailable) { throw reject("TARGET_NOT_ACTIONABLE"); }
            } else {
                admitted.retrievalInvocation = session.contextBoundary(() -> {
                    synchronized (session.lock) { requireWorkDispatch(admitted); }
                    var query = (ContextPreparationRequest.Retrieval) admitted.request;
                    return ContextRetrieval.prepare(new ContextRetrievalQuery(session.publicRef, admitted.receipt.commandRef(), actor,
                                    query.query(), query.maxItems(), admitted.deadline, () -> admitted.cancelled || session.closed),
                            admitted.retrievalPolicy.sources(), (int) limits.maxSourceItems(), (int) limits.maxCandidateBytes(), session.clock);
                });
            }
            // A rejected logical-call admission retains neither bytes nor a phantom command.
            // The same owner lock keeps these prevalidated reservations valid through publication.
            reserve(sourceBytes);
            session.retainMemoryMaterial(sourceEvidence, 4_194_304);
            session.retainMemoryMaterial(source, 4_194_304);
            admitted.materialRefs.add(source.digest());
            var entry = new AgentSession.CommandEntry(null, null, receipt, intent);
            session.commands.put(key, entry); work.put(receipt.commandRef(), admitted);
            session.append(origin, "command.accepted", entry); admitted.revision = session.revision;
        }
        if (admitted.call != null) admitted.call.result().whenComplete((response, failure) -> finishSummary(admitted, response, failure));
        else admitted.retrievalInvocation.stage().whenComplete((candidate, failure) -> finishRetrieval(admitted, candidate, failure));
        scheduleDeadline(admitted);
        return admitted.receipt;
    }

    CommandReceipt cancel(CommandRef preparation, String key,
            CommandIntentInput.IntentActor actor, Runnable authorization) {
        var intent = CommandIntentCodec.encode(new CommandIntentInput.CancelContextWork(session.publicRef, actor, preparation, Optional.empty()));
        Work target;
        CommandReceipt receipt;
        synchronized (session.lock) {
            authorization.run(); var previous = session.previous(CommandKeys.require(key), intent.digest());
            if (previous != null) return previous.original;
            if (session.closed || session.sealed) throw reject("SESSION_SEALED");
            target = required(preparation);
            if (target.cancelReceipt != null) throw reject("TARGET_NOT_ACTIONABLE");
            settleCompleted(target);
            receipt = session.original(CommandReceipt.Kind.CANCEL_CONTEXT_WORK,
                    new CommandReceipt.ContextWorkTargeted(session.publicRef, preparation), intent);
            var command = new AgentSession.CommandEntry(null, null, receipt, intent);
            session.commands.put(key, command); target.cancelReceipt = receipt; target.cancelled = true;
            if (target.pending()) { target.execution = ContextWorkResponse.Execution.CANCELLED; target.failureCode = "CONTEXT_CANCELLED"; }
            releaseDeadline(target);
            session.append(null, "command.accepted", command); target.revision = session.revision;
        }
        if (target.call != null) target.call.cancel("Context preparation cancelled");
        if (target.retrievalInvocation != null) target.retrievalInvocation.cancel();
        return receipt;
    }

    ContextWorkResponse observe(CommandRef preparation) {
        return observe(preparation, () -> {});
    }

    /** Captures Session facts before reading the independently observed original attempt facts. */
    ContextWorkResponse observe(CommandRef preparation, Runnable readAuthority) {
        WorkObservation observed;
        synchronized (session.lock) {
            readAuthority.run();
            Work item = required(preparation);
            var candidate = Optional.ofNullable(item.candidateRef).map(ref -> new ContextWorkResponse.Candidate(
                    ref, item.sourceManifest.digest(), item.request.expectedContextRevision(), item.expiresAt, availability(item)));
            observed = new WorkObservation(item, session.views.readCut(), item.receipt, item.request, item.revision,
                    item.deadline, item.execution, item.sourceManifest.digest(), candidate, List.copyOf(item.adoptions),
                    Optional.ofNullable(item.failureCode), attemptRead(item));
        }
        try {
            var attempts = attempts(observed.attemptRead());
            Optional<ContextWorkResponse.AttemptObservation> attemptObservation = observed.request().kind() == ContextPreparationRequest.Kind.SUMMARY
                    ? Optional.of(new ContextWorkResponse.AttemptObservation(ContextWorkCodec.attemptStateRef(
                            (CommandReceipt.ContextWorkAccepted)observed.receipt().result(), attempts), session.now()))
                    : Optional.empty();
            return new ContextWorkResponse(observed.readCut(), observed.receipt(), observed.request(), observed.revision(),
                    observed.deadline(), observed.execution(), Optional.of(observed.sourceManifestRef()), observed.candidate(),
                    attempts, attemptObservation, observed.adoptions(), observed.failureCode());
        } finally {
            synchronized (session.lock) {
                readAuthority.run();
                requireObservedWork(observed.work());
            }
        }
    }

    /** Resolves only this Session's exposed Context evidence, without changing its retention or revision. */
    Optional<byte[]> material(String digest) {
        return material(digest, () -> {});
    }

    Optional<byte[]> material(String digest, Runnable readAuthority) {
        List<Work> originalWork;
        List<AttemptRead> reads = new ArrayList<>();
        byte[] retained = null;
        synchronized (session.lock) {
            readAuthority.run();
            originalWork = List.copyOf(work.values());
            for (Work value : originalWork) {
                if (value.materialRefs.contains(digest)) {
                    retained = session.privateEvidence.get(digest);
                    if (retained == null) throw unavailable("context.provenance-unavailable");
                    break;
                }
            }
            if (retained == null) for (Work value : originalWork) {
                var read = attemptRead(value);
                if (read != null) reads.add(read);
            }
        }
        try {
            if (retained != null) return Optional.of(retained.clone());
            for (AttemptRead read : reads) {
                var facts = physicalAttempts(read);
                for (var fact : facts) {
                    var response = fact.attempt().response();
                    if (response.isEmpty()) continue;
                    CanonicalMaterial material;
                    try { material = responseMaterial(response.orElseThrow()); }
                    catch (IllegalArgumentException unavailableMaterial) { continue; }
                    if (material.digest().equals(digest)) return Optional.of(material.bytes());
                }
            }
            return Optional.empty();
        } finally {
            synchronized (session.lock) {
                readAuthority.run();
                originalWork.forEach(this::requireObservedWork);
            }
        }
    }

    private void requireObservedWork(Work value) {
        if (work.get(value.receipt.commandRef()) != value) throw reject("NOT_FOUND");
    }

    private record WorkObservation(Work work, ReadCut readCut,
            CommandReceipt receipt, ContextPreparationRequest request,
            long revision, Instant deadline, ContextWorkResponse.Execution execution, String sourceManifestRef,
            Optional<ContextWorkResponse.Candidate> candidate, List<ContextWorkResponse.Adoption> adoptions,
            Optional<String> failureCode, AttemptRead attemptRead) {}

    private record AttemptRead(ModelAttemptEvidence evidence, ModelRequest request, ModelCallContext context) {}

    private AttemptRead attemptRead(Work value) {
        return value.modelEvidence == null || value.call == null ? null
                : new AttemptRead(value.modelEvidence, value.modelRequest, value.call.context());
    }

    private List<ModelAttemptStore.AttemptEvidence> physicalAttempts(AttemptRead read) {
        var facts = read.evidence().physicalAttempts(read.request(), read.context());
        if (facts.size() > limits.maxModelAttemptsPerPreparation()) throw unavailable("context.attempt-capacity");
        return facts;
    }

    void requireSelection(ContextUse selection, Runnable authorization) {
        authorization.run(); Work value = required(selection.preparation());
        if (value.candidateRef == null || !value.candidateRef.equals(selection.candidateMaterialRef())
                || selection.expectedContextRevision() != contextRevision || selection.expectedContextRevision() != value.request.expectedContextRevision()
                || availability(value) != ContextWorkResponse.CandidateState.AVAILABLE) throw reject("PRECONDITION_FAILED");
        value.requireCurrent();
    }

    private void requireStepSelection(ContextUse selection, Runnable authorization) {
        if (selection.expectedContextRevision() != contextRevision) throw unavailable("context.revision-conflict");
        try { requireSelection(selection, authorization); }
        catch (SessionCommandRejectedException rejected) { throw unavailable("context.selection-unavailable"); }
    }

    boolean hasPending() { return work.values().stream().anyMatch(Work::pending); }
    interface Dependency {
        void requireCurrent(Set<Work> visited);
        void checkAt(Instant at);
    }
    List<AgentMessage> summarySourcePrefix(AgentSession.TurnEntry turn) {
        synchronized (session.lock) {
            if (turn.contextUse.isEmpty()) return List.of();
            var selection = turn.contextUse.orElseThrow();
            var selected = required(selection.preparation());
            if (!(selected.request instanceof ContextPreparationRequest.Summary)) return List.of();
            requireStepSelection(selection, turn.contextAuthorization);
            return selected.canonicalPrefix;
        }
    }

    private List<AgentMessage> canonicalSourcePrefix(PreparedSourceContext prepared) {
        var evidence = prepared.evidence();
        // Kept and omitted facts together describe the original raw window.
        // Recover their bodies only from this Session's append-only authority.
        var expected = new LinkedHashMap<MessageId, String>();
        for (var source : evidence.history()) {
            if (expected.putIfAbsent(source.messageId(), source.messageDigest()) != null)
                throw unavailable("context.source-prefix-changed");
        }
        for (var source : evidence.omitted()) {
            if (expected.putIfAbsent(source.messageId(), source.messageDigest()) != null)
                throw unavailable("context.source-prefix-changed");
        }
        if (expected.isEmpty() || expected.size() >= RunLimits.MAX_INPUT_MESSAGES)
            throw unavailable("context.source-prefix-changed");
        var canonical = new ArrayList<AgentMessage>();
        var seen = new HashSet<MessageId>();
        int first = Math.max(0, session.committed.size() - (RunLimits.MAX_INPUT_MESSAGES + 1));
        for (int index = first; index < session.committed.size(); index++) {
            var message = session.committed.get(index).message();
            var digest = expected.get(message.id());
            if (digest == null) {
                if (!canonical.isEmpty()) throw unavailable("context.source-prefix-changed");
                continue;
            }
            if (!seen.add(message.id()) || !digest.equals(SourceMessageDigests.messageDigest(message)))
                throw unavailable("context.source-prefix-changed");
            canonical.add(message);
            if (canonical.size() == expected.size()) {
                var keptIds = evidence.history().stream().map(MessageSourceLineage::messageId).toList();
                var omittedIds = evidence.omitted().stream().map(OmittedSourceMessage::messageId).toList();
                var kept = new HashSet<>(keptIds);
                var omitted = new HashSet<>(omittedIds);
                if (!canonical.stream().map(AgentMessage::id).filter(kept::contains).toList().equals(keptIds)
                        || !canonical.stream().map(AgentMessage::id).filter(omitted::contains).toList().equals(omittedIds))
                    throw unavailable("context.source-prefix-changed");
                var transcript = new ArrayList<AgentMessage>(canonical.size() + 1);
                transcript.add(prepared.context().conversation().get(0));
                transcript.addAll(canonical);
                AgentTranscript.persisted(transcript);
                return List.copyOf(canonical);
            }
        }
        throw unavailable("context.source-prefix-changed");
    }

    StepSourceResolver sources(AgentSession.TurnEntry turn) { return new Sources(turn); }

    LocalMemorySourceFence memorySourceFence(LocalContextLineage.Closure closure) {
        synchronized (session.lock) {
            if (closure.operations().isEmpty()) return LocalMemorySourceFence.NONE;
            var checks = new ArrayList<Consumer<Instant>>();
            for (var operation : closure.operations()) {
                Dependency source = dependencies(List.of(operation)).get(0);
                // Captured nonblocking checks do not enter an ancestor Session or Memory lock.
                checks.add(source::checkAt);
            }
            return new LocalMemorySourceFence(closure, checks);
        }
    }

    void close() {
        synchronized (session.lock) {
            for (Work value : work.values()) {
                value.cancelled = true;
                if (value.pending()) { value.execution = ContextWorkResponse.Execution.CANCELLED; value.failureCode = "CONTEXT_OWNER_CLOSED"; changed(value); }
            }
        }
    }

    private final class Sources implements StepSourceResolver {
        private final AgentSession.TurnEntry turn;
        private final LocalMemorySources memory;
        Sources(AgentSession.TurnEntry turn) { this.turn = turn; memory = session.memory == null ? null : new LocalMemorySources(session, turn); }
        @Override public PreparedSourceContext prepare(HarnessStepContext original) {
            synchronized (session.lock) {
                PreparedSourceContext base;
                if (memory != null) base = memory.prepare(original);
                else {
                    var history = new ArrayList<MessageSourceLineage>();
                    Map<MessageId, SessionEntry> entries = null;
                    for (var message : original.conversation()) {
                        if (message.role() == MessageRole.SYSTEM) continue;
                        if (entries == null) {
                            entries = new HashMap<>();
                            for (var committed : session.committed)
                                entries.putIfAbsent(committed.message().id(), committed);
                        }
                        var entry = entries.get(message.id());
                        if (entry == null) throw unavailable("context.provenance-unavailable");
                        var owned = session.memoryLineage.get(message.id());
                        if (owned == null) throw unavailable("context.provenance-unavailable");
                        history.add(LocalMemorySources.verify(session, entry, owned));
                    }
                    base = new PreparedSourceContext(original, List.of(), new StepSourceEvidence(List.of(), List.of(), history, List.of()));
                }
                var closure = LocalContextLineage.fromEvidence(session, base.evidence());
                var ancestors = dependencies(closure.operations());
                requireSources(closure.claims(), ancestors, turn.memoryAuthorization, turn.contextAuthorization);
                var claims = new LinkedHashSet<>(base.evidence().claims());
                var items = new ArrayList<>(base.contextItems());
                var operations = new ArrayList<ContextOperationEvidence>();
                Optional<OwnedContextSummary> summary = Optional.empty();
                Optional<OwnedContextRetrieval> retrievalProjection = Optional.empty();
                if (turn.contextUse.isPresent()) {
                    var use = turn.contextUse.orElseThrow(); Work selected = required(use.preparation());
                    if (turn.contextAdopted == null) requireStepSelection(use, turn.contextAuthorization);
                    else if (turn.contextAdopted != selected) throw unavailable("context.selection-changed");
                    selected.requireCurrent(); claims.addAll(selected.closure.claims());
                    long revision = turn.contextAdopted == null ? contextRevision + 1 : turn.contextAdoptionRevision;
                    MessageId projectionId = MessageId.of("context_" + selected.receipt.commandRef().commandId());
                    ContextOperationEvidence operation;
                    if (selected.summary != null) {
                        if (!selected.summary.matchesPrefix(base.context().conversation())) throw unavailable("context.source-prefix-changed");
                        operation = ContextOperationEvidence.of(selected.receipt.commandRef(), selected.candidateRef, selected.sourceManifest.digest(), revision, projectionId, selected.summary);
                        summary = Optional.of(new OwnedContextSummary(selected.summary, operation));
                    } else {
                        var message = AgentMessage.context(projectionId, new String(selected.retrieval.content().bytes(), StandardCharsets.UTF_8), Map.of());
                        operation = new ContextOperationEvidence(ContextOperationEvidence.Kind.RETRIEVAL, selected.receipt.commandRef(), selected.candidateRef,
                                selected.sourceManifest.digest(), revision, projectionId, SourceMessageDigests.messageDigest(message), List.of());
                        retrievalProjection = Optional.of(new OwnedContextRetrieval(message.requireTextOnly(), operation));
                    }
                    operations.add(operation);
                }
                var sourceBindings = session.memory == null ? List.<MemorySourceBinding>of() : session.memory.closure(claims, session.now());
                var evidence = new StepSourceEvidence(List.copyOf(claims), sourceBindings, base.evidence().history(), base.evidence().omitted(), operations);
                var prepared = new PreparedSourceContext(base.context(), items, evidence, summary, retrievalProjection);
                turn.contextPrepared = prepared;
                return prepared;
            }
        }
        @Override public LocalSourcePermit bind(PreparedSourceContext prepared, HarnessStepSnapshot snapshot) {
            synchronized (session.lock) {
                var base = memory == null ? null : memory.bind(prepared, snapshot);
                var permit = new Permit(turn, prepared, snapshot, base); turn.sourcePermit = permit; return permit;
            }
        }
    }

    private final class Permit implements LocalSourcePermit {
        final AgentSession.TurnEntry turn; final PreparedSourceContext prepared; final HarnessStepSnapshot snapshot; final LocalSourcePermit base;
        final LocalContextLineage.Closure closure; final List<Dependency> ancestors;
        boolean admitted, observed;
        Permit(AgentSession.TurnEntry turn, PreparedSourceContext prepared, HarnessStepSnapshot snapshot, LocalSourcePermit base) {
            this.turn=turn; this.prepared=prepared; this.snapshot=snapshot; this.base=base;
            closure=LocalContextLineage.fromEvidence(session,prepared.evidence()); ancestors=dependencies(closure.operations());
            for(var operation:prepared.evidence().operations()) {
                if(snapshot.providerRequest().messages().stream().noneMatch(message -> message.id().equals(operation.projectedMessageId())
                        && SourceMessageDigests.messageDigest(message).equals(operation.projectedMessageDigest())))
                    throw unavailable("context.projection-missing");
            }
        }
        @Override public StepSourceEvidence sourceEvidence(){return prepared.evidence();}
        private void current() {
            if(session.closed||turn.status.terminal()||session.active!=turn||!prepared.context().runId().value().equals(turn.executionId)
                    ||prepared.context().cancellationToken().isCancellationRequested()) throw unavailable("context.step-closed");
            requireSources(closure.claims(),ancestors,turn.memoryAuthorization,turn.contextAuthorization);
        }
        @Override public AdmissionDecision admitProvider(ModelRequest request,ModelCallContext call) {
            synchronized(session.lock) {
                try {
                    if(admitted||request!=snapshot.providerRequest()||!call.runId().equals(prepared.context().runId())||!call.turnId().equals(prepared.context().turnId()))throw unavailable("context.step-binding-mismatch");
                    current(); Work selected=turn.contextUse.map(use->required(use.preparation())).orElse(null);
                    if(selected!=null&&turn.contextAdopted==null)requireStepSelection(turn.contextUse.orElseThrow(),turn.contextAuthorization);
                    if(base!=null){var result=base.admitProvider(request,call);if(result.outcome()!=AdmissionDecision.Outcome.ACCEPT)return result;}
                    else {var material=InternalMaterialCodec.encode(prepared.evidence().fields(),4_194_304);session.reserveMemoryEvidence(material.byteLength()+8192);session.retainMemoryMaterial(material,4_194_304);}
                    if(selected!=null&&turn.contextAdopted==null) {
                        if(selected.adoptions.size()>=limits.maxAdoptionsPerPreparation())throw unavailable("context.adoption-capacity");
                        var adoption=new ContextWorkResponse.Adoption(TurnRef.of(session.publicRef,turn.turnRef().turnId()),call.runId(),call.turnId(),snapshot.digest(),contextRevision+1,session.now());
                        selected.adoptions.add(adoption);contextRevision++;turn.contextAdopted=selected;turn.contextAdoptionRevision=contextRevision;changed(selected);
                    }
                    admitted=true;return AdmissionDecision.accept();
                }catch(RuntimeException failure){return denied(failure);}
            }
        }
        @Override public AdmissionDecision recheckProvider() {
            synchronized (session.lock) {
                try {
                    if (!admitted || observed) throw unavailable("context.step-binding-mismatch");
                    current();
                    return base == null ? AdmissionDecision.accept() : base.recheckProvider();
                } catch (RuntimeException failure) { return denied(failure); }
            }
        }
        @Override public AdmissionDecision observeProvider(ModelResponse response){synchronized(session.lock){try{if(!admitted||observed)throw unavailable("context.step-binding-mismatch");observed=true;current();if(base!=null)return base.observeProvider(response);int slots=Math.addExact(response.message().toolCalls().size(),4);session.reserveMemoryEvidence(4096L*slots);session.memoryLineageSlots.merge(prepared.evidence().digest(),slots,Math::addExact);return AdmissionDecision.accept();}catch(RuntimeException e){return denied(e);}}}
        @Override public AdmissionDecision admitTool(ToolInvocation call,ToolExecutionContext context){synchronized(session.lock){try{if(!admitted||!observed||!call.runId().equals(prepared.context().runId())||!call.turnId().equals(prepared.context().turnId()))throw unavailable("context.step-binding-mismatch");current();return base==null?AdmissionDecision.accept():base.admitTool(call,context);}catch(RuntimeException e){return denied(e);}}}
        @Override public AdmissionDecision beforeCausalAppend(CausalBoundary boundary,List<SessionEntry> entries){synchronized(session.lock){try{if(!admitted||!observed||entries.stream().anyMatch(e->!e.runId().equals(prepared.context().runId())))throw unavailable("context.step-binding-mismatch");current();return base==null?AdmissionDecision.accept():base.beforeCausalAppend(boundary,entries);}catch(RuntimeException e){return denied(e);}}}
    }

    private final class SummaryAuthority implements RunStepAuthority {
        final Work value; SummaryAuthority(Work value){this.value=value;}
        @Override public AdmissionDecision admitProvider(ModelRequest request,ModelCallContext context){synchronized(session.lock){try{requireWorkDispatch(value);value.execution=ContextWorkResponse.Execution.RUNNING;changed(value);return AdmissionDecision.accept();}catch(RuntimeException failure){return denied(failure);}}}
        @Override public AdmissionDecision recheckProvider() {
            synchronized (session.lock) {
                try { requireWorkDispatch(value); return AdmissionDecision.accept(); }
                catch (RuntimeException failure) { return denied(failure); }
            }
        }
        @Override public AdmissionDecision observeProvider(ModelResponse response){synchronized(session.lock){try{value.requireCurrent();Instant at=session.now();if(!at.isBefore(value.deadline))throw unavailable("context.deadline");value.responseAcceptedAt=at;return AdmissionDecision.accept();}catch(RuntimeException failure){return denied(failure);}}}
    }

    private void finishSummary(Work value,ModelResponse response,Throwable failure) {
        synchronized(session.lock) {
            if(!value.pending())return;
            try {
                if(failure!=null)throw unavailable("context.model-failed");
                var summary=ContextSummaryCandidate.fromResponse(value.prefix,response,((ContextPreparationRequest.Summary)value.request).maxSummaryCharacters());
                var material=InternalMaterialCodec.encode(Map.of("schema","cfa.context-summary/1","sourceManifestRef",value.sourceManifest.digest(),"summary",summary.summary()),(int)limits.maxCandidateBytes());
                Instant expiresAt=Objects.requireNonNull(value.responseAcceptedAt).plus(options.candidateLifetime()).truncatedTo(ChronoUnit.MICROS);
                var facts=value.modelEvidence.physicalAttempts(value.modelRequest,value.call.context());
                if(facts.size()>limits.maxModelAttemptsPerPreparation())throw unavailable("context.attempt-capacity");
                boolean responseObserved=facts.stream().flatMap(fact->fact.attempt().response().stream())
                        .anyMatch(original->responseRef(original).isPresent());
                if(!responseObserved)throw unavailable("context.model-evidence-unavailable");
                // The original attempt store owns response bytes. This owner retains
                // only its candidate; observation cannot spend that retention budget.
                reserve(preparationBytes(List.of(material)));
                session.retainMemoryMaterial(material,(int)limits.maxCandidateBytes());
                value.materialRefs.add(material.digest());
                value.summary=summary;value.candidateRef=material.digest();value.expiresAt=expiresAt;value.execution=ContextWorkResponse.Execution.SUCCEEDED;
            }catch(RuntimeException rejected){value.execution=ContextWorkResponse.Execution.FAILED;value.failureCode=code(rejected);value.summary=null;value.candidateRef=null;}
            changed(value);
        }
    }
    private void finishRetrieval(Work value,ContextRetrievalCandidate candidate,Throwable failure) {
        synchronized(session.lock) {
            if(!value.pending())return;
            try {
                if(failure!=null)throw unavailable("context.retrieval-failed");
                var manifest=InternalMaterialCodec.encode(Map.of("schema","cfa.context-retrieval-source/1","originalSourceRef",value.sourceManifest.digest(),"retrievalManifestRef",candidate.manifest().digest()),4_194_304);
                Instant expiresAt=candidate.confirmedAt().plus(options.candidateLifetime()).truncatedTo(ChronoUnit.MICROS);
                reserve(preparationBytes(List.of(candidate.content(),candidate.manifest(),manifest)));
                session.retainMemoryMaterial(candidate.content(),(int)limits.maxCandidateBytes());session.retainMemoryMaterial(candidate.manifest(),4_194_304);session.retainMemoryMaterial(manifest,4_194_304);
                value.materialRefs.addAll(List.of(candidate.content().digest(), candidate.manifest().digest(), manifest.digest()));
                value.retrieval=candidate;value.sourceManifest=manifest;value.candidateRef=candidate.content().digest();value.expiresAt=expiresAt;value.execution=ContextWorkResponse.Execution.SUCCEEDED;
            }catch(RuntimeException rejected){value.execution=ContextWorkResponse.Execution.FAILED;value.failureCode=code(rejected);}
            changed(value);
        }
    }
    private void scheduleDeadline(Work value) {
        synchronized (session.lock) {
            if (!value.pending()) return;
            long delay = Math.max(1, Duration.between(session.now(), value.deadline).toMillis() + 1);
            CompletableFuture<Void> timer = new CompletableFuture<>();
            value.deadlineTimer = timer;
            // The JDK timer only publishes a notification; owner work never blocks its timer thread.
            timer.thenRunAsync(() -> {
                synchronized (session.lock) {
                    if (value.deadlineTimer != timer) return;
                    value.deadlineTimer = null;
                    settleCompleted(value);
                    if (!value.pending()) return;
                    if (session.now().isBefore(value.deadline)) {
                        scheduleDeadline(value);
                        return;
                    }
                    value.cancelled = true;
                    value.execution = ContextWorkResponse.Execution.FAILED;
                    value.failureCode = "context.deadline";
                    changed(value);
                }
                if (value.call != null) value.call.cancel("Context deadline elapsed");
                if (value.retrievalInvocation != null) value.retrievalInvocation.cancel();
            });
            timer.completeOnTimeout(null, delay, TimeUnit.MILLISECONDS);
        }
    }

    private void releaseDeadline(Work value) {
        CompletableFuture<Void> timer = value.deadlineTimer;
        value.deadlineTimer = null;
        if (timer != null) timer.cancel(false);
    }
    private void settleCompleted(Work value) {
        if (!value.pending()) return;
        var result = value.call != null ? value.call.result().toCompletableFuture()
                : value.retrievalInvocation.stage().toCompletableFuture();
        if (!result.isDone()) return;
        Object response = null; Throwable failure = null;
        try { response = result.join(); } catch (CompletionException | CancellationException rejected) { failure = rejected; }
        if (value.call != null) finishSummary(value, (ModelResponse) response, failure);
        else finishRetrieval(value, (ContextRetrievalCandidate) response, failure);
    }
    private void requireWorkDispatch(Work value){if(!work.containsKey(value.receipt.commandRef()))throw unavailable("context.not-admitted");value.requireCurrent();if(!session.now().isBefore(value.deadline))throw unavailable("context.deadline");}
    private void open(){if(session.closed||session.sealed)throw reject("SESSION_SEALED");if(session.newWorkClosed)throw reject("SESSION_NEW_WORK_CLOSED");}
    private Work required(CommandRef ref){Work value=work.get(ref);if(value==null)throw reject("NOT_FOUND");return value;}
    private void changed(Work value){if(!value.pending())releaseDeadline(value);session.append(null,"context.changed",null);value.revision=session.revision;}
    private void reserve(long bytes){if(bytes<0||bytes>limits.maxRetainedCandidateBytes()-retainedBytes)throw new SessionCapacityException();session.reserveMemoryEvidence(bytes);retainedBytes+=bytes;}
    private long preparationBytes(List<CanonicalMaterial> materials) {
        long bytes = 0;
        var unique = new HashSet<String>();
        for (var material : materials) {
            byte[] retained = session.privateEvidence.get(material.digest());
            if (retained != null && !Arrays.equals(retained, material.bytes())) throw new IllegalStateException("Context material identity conflict");
            if (retained == null && unique.add(material.digest())) bytes += material.byteLength();
        }
        if (bytes > limits.maxRetainedCandidateBytes() - retainedBytes) throw new SessionCapacityException();
        if (bytes > 16_777_216 - session.memoryEvidenceAllocated) throw unavailable("memory.evidence-capacity");
        return bytes;
    }
    private ContextWorkResponse.CandidateState availability(Work value){if(value.cancelled)return ContextWorkResponse.CandidateState.INVALIDATED;try{value.requireCurrent();}catch(RuntimeException denied){return ContextWorkResponse.CandidateState.INVALIDATED;}if(!session.now().isBefore(value.expiresAt))return ContextWorkResponse.CandidateState.EXPIRED;return contextRevision==value.request.expectedContextRevision()?ContextWorkResponse.CandidateState.AVAILABLE:ContextWorkResponse.CandidateState.SUPERSEDED;}
    private List<Dependency> dependencies(List<ContextOperationEvidence> operations){
        var result=new LinkedHashSet<Dependency>();
        for(var operation:operations){
            if(!operation.operation().scope().equals(session.publicRef.scope())){
                var inherited=session.forkOrigin==null?null:session.forkOrigin.contextDependencies.get(operation.operation());
                if(inherited==null||inherited.operation().kind()!=operation.kind()
                        ||!inherited.operation().candidateMaterialRef().equals(operation.candidateMaterialRef())
                        ||!inherited.operation().sourceManifestRef().equals(operation.sourceManifestRef())
                        ||!inherited.operation().sourceMessageDigests().equals(operation.sourceMessageDigests()))throw unavailable("context.provenance-unavailable");
                result.add(inherited);
            }else{
                Work value=required(operation.operation());
                if(!Objects.equals(value.candidateRef,operation.candidateMaterialRef())||!value.sourceManifest.digest().equals(operation.sourceManifestRef()))throw unavailable("context.provenance-unavailable");
                result.add(value);
            }
        }
        return List.copyOf(result);
    }
    private void requireSources(List<MemoryClaimVersion> claims,List<Dependency> dependencies,Runnable memoryAuthority,Runnable contextAuthority){requireSources(claims,dependencies,memoryAuthority,contextAuthority,Collections.newSetFromMap(new IdentityHashMap<>()));}
    private void requireSources(List<MemoryClaimVersion> claims,List<Dependency> dependencies,Runnable memoryAuthority,Runnable contextAuthority,Set<Work> visited){if(!claims.isEmpty()){memoryAuthority.run();if(session.memory==null)throw unavailable("context.memory-unavailable");synchronized(session.memory.lock){session.memory.requireValid(claims,session.now());}}if(!dependencies.isEmpty())contextAuthority.run();for(var source:dependencies)source.requireCurrent(visited);}
    private static SessionCommandRejectedException reject(String code){return new SessionCommandRejectedException(code);}
    private static SessionAppendRejectedException unavailable(String code){return new SessionAppendRejectedException(code,"Original Context source is unavailable");}
    private static String code(Throwable failure){if(failure instanceof SessionAppendRejectedException e)return e.reasonCode();if(failure instanceof SessionCommandRejectedException e)return e.code();return "context.preparation-failed";}
    private static AdmissionDecision denied(RuntimeException failure){return AdmissionDecision.reject(code(failure),"Original Context authority or source is unavailable");}

    // This becomes ordinary USER text. A journal codec would expose opaque
    // continuations, host metadata and private resource identifiers to a model.
    private static Map<String, Object> summaryMessage(AgentMessage original) {
        AgentMessage message = ToolResultFactProjection.forProvider(original);
        Map<String, Object> visible = new LinkedHashMap<>();
        visible.put("role", message.role().name());
        visible.put("content", message.content().stream().map(part ->
                part instanceof MessageContent.Text text ? text.value() : "[non-text content omitted]").toList());
        visible.put("toolCalls", message.toolCalls().stream().map(call ->
                Map.of("id", call.id().value(), "toolName", call.toolName(), "input", call.input().raw())).toList());
        message.inResponseTo().ifPresent(id -> visible.put("inResponseTo", id.value()));
        message.toolResult().ifPresent(fact -> visible.put("toolResult", ToolResultFactProjection.header(fact)));
        message.toolResultPayload().ifPresent(payload -> {
            visible.put("output", payload.parts().stream().map(part ->
                    part instanceof ToolResultPayload.Text text ? text.value() : "[non-text output omitted]").toList());
            payload.structuredJson().ifPresent(json -> visible.put("structuredJson", json));
        });
        return Map.copyOf(visible);
    }

    private ModelRequest summaryRequest(Work value){
        var source=InternalMaterialCodec.encode(Map.of("messages",value.prefix.stream().map(LocalContextOperations::summaryMessage).toList()),16_777_216);
        return new ModelRequest(List.of(AgentMessage.system(MessageId.of("context_instructions_"+value.receipt.commandRef().commandId()),value.summaryPolicy.instructions()),AgentMessage.user(MessageId.of("context_source_"+value.receipt.commandRef().commandId()),new String(source.bytes(),StandardCharsets.UTF_8))),List.of(),value.origin.currentStep.modelRequest().options());
    }
    private List<ContextWorkResponse.ModelAttempt> attempts(AttemptRead read){
        if(read==null)return List.of();
        var facts=physicalAttempts(read);
        return facts.stream().map(fact->{
            var attempt=fact.attempt();var id=attempt.reservation().identity();
            var response=attempt.response().flatMap(LocalContextOperations::responseRef);
            return new ContextWorkResponse.ModelAttempt(id.callId()+"_"+id.number(),"sha256:"+attempt.reservation().bindingDigest(),response,reportedUsage(fact));
        }).toList();
    }
    private static Optional<String> responseRef(ModelResponse response){
        try{return Optional.of(responseMaterial(response).digest());}
        catch(IllegalArgumentException unavailableMaterial){return Optional.empty();}
    }
    private static CanonicalMaterial responseMaterial(ModelResponse response){
        var fields=new LinkedHashMap<String,Object>(AgentObservationCodec.encodeResponse(response));
        fields.put("usage",DiagnosticValues.usage(response.usage()));
        return InternalMaterialCodec.encode(Map.of("schema","cfa.context-model-response/1","response",fields),16_777_216);
    }
    private static ModelUsage reportedUsage(ModelAttemptStore.AttemptEvidence fact){
        return ModelAttemptUsage.project(fact).usage();
    }

    final class Work implements Dependency {
        final CommandReceipt receipt;final ContextPreparationRequest request;final AgentSession.TurnEntry origin;final Instant deadline;
        final ContextOptions.PolicyContext policyContext;final ContextOptions.SummaryPolicy summaryPolicy;final ContextOptions.RetrievalPolicy retrievalPolicy;
        final List<AgentMessage> prefix,canonicalPrefix;final LocalContextLineage.Closure closure;final List<Dependency> dependencies;final Runnable useAuthority,memoryAuthority;
        final CancellationToken originCancellation;
        final List<ContextWorkResponse.Adoption> adoptions=new ArrayList<>();
        final Set<String> materialRefs=new HashSet<>();
        volatile boolean cancelled;long revision;ContextWorkResponse.Execution execution=ContextWorkResponse.Execution.QUEUED;String failureCode;
        CanonicalMaterial sourceManifest;String candidateRef;Instant expiresAt,responseAcceptedAt;ContextSummaryCandidate summary;ContextRetrievalCandidate retrieval;
        AgentModel model;ModelAttemptEvidence modelEvidence;ModelRequest modelRequest;RunModelCallScope.Call call;SessionBoundaryInvoker.Invocation<ContextRetrievalCandidate> retrievalInvocation;
        // Notification ownership only; execution remains the authoritative Work state.
        CompletableFuture<Void> deadlineTimer;
        CommandReceipt cancelReceipt;
        Work(CommandReceipt receipt,ContextPreparationRequest request,AgentSession.TurnEntry origin,Instant deadline,ContextOptions.PolicyContext policyContext,ContextOptions.SummaryPolicy summaryPolicy,ContextOptions.RetrievalPolicy retrievalPolicy,List<AgentMessage> prefix,List<AgentMessage> canonicalPrefix,LocalContextLineage.Closure closure,List<Dependency> dependencies,Runnable useAuthority,Runnable memoryAuthority){this.receipt=receipt;this.request=request;this.origin=origin;this.deadline=deadline;this.policyContext=policyContext;this.summaryPolicy=summaryPolicy;this.retrievalPolicy=retrievalPolicy;this.prefix=prefix;this.canonicalPrefix=List.copyOf(canonicalPrefix);this.closure=closure;this.dependencies=dependencies;this.useAuthority=useAuthority;this.memoryAuthority=memoryAuthority;this.originCancellation=origin.contextPrepared.context().cancellationToken();}
        @Override public void checkAt(Instant at){
            if(cancelled||originCancellation.isCancellationRequested())throw unavailable("context.cancelled");
            useAuthority.run();
            if(!(summaryPolicy!=null?summaryPolicy.allowed().test(policyContext):retrievalPolicy.allowed().test(policyContext)))throw unavailable("context.policy-revoked");
            if(retrieval!=null&&!retrieval.current(at))throw unavailable("context.source-invalidated");
        }
        boolean pending(){return execution==ContextWorkResponse.Execution.QUEUED||execution==ContextWorkResponse.Execution.RUNNING;}
        void requireCurrent(){requireCurrent(Collections.newSetFromMap(new IdentityHashMap<>()));}
        @Override public void requireCurrent(Set<Work> visited){if(!visited.add(this))return;if(cancelled||session.closed||origin.modelCalls.snapshot().revoked())throw unavailable("context.cancelled");useAuthority.run();if(!(summaryPolicy!=null?summaryPolicy.allowed().test(policyContext):retrievalPolicy.allowed().test(policyContext)))throw unavailable("context.policy-revoked");requireSources(closure.claims(),dependencies,memoryAuthority,useAuthority,visited);if(retrieval!=null&&!retrieval.current(session.now()))throw unavailable("context.source-invalidated");}
    }
}
