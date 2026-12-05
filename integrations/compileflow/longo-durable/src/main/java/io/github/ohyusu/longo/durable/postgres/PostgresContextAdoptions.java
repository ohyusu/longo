package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.receipt;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.digest;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.wire.MemoryCodec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ResolvedContextItem;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime.ResultSelection;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.harness.step.*;
import io.github.ohyusu.longo.harness.context.ContextSummaryCandidate;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** Context selection is a participant in the original selected-result transaction, never a second ledger. */
final class PostgresContextAdoptions {
    static final String SCHEMA = "cfa.context-result-adoption/1";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_STEPS = 4096;
    private static final long MAX_HISTORY_BYTES = 64L * 1024 * 1024;
    private final String scope;
    private final SessionContractSettings settings;
    private final PostgresSessionContextViews views;
    private final boolean contextConfigured;
    private DurableAgentDeploymentSource deployments;
    private final Map<String, PostgresMemorySource.Material> capturedMaterials;

    PostgresContextAdoptions(String scope, SessionContractSettings settings, PostgresContextRetrievalBindings bindings) {
        this(scope,settings,bindings,Optional.empty());
    }
    PostgresContextAdoptions(String scope,SessionContractSettings settings,PostgresContextRetrievalBindings bindings,
            Optional<PostgresContextSummaryBindings> summaries) {
        this.scope = scope; this.settings = settings;
        this.views = new PostgresSessionContextViews(scope, settings, bindings,summaries);
        this.contextConfigured = bindings != null;
        this.views.sourceAdoptions(this);
        this.capturedMaterials = null;
    }

    private PostgresContextAdoptions(PostgresContextAdoptions original,
            Map<String, PostgresMemorySource.Material> capturedMaterials) {
        this.scope = original.scope;
        this.settings = original.settings;
        this.views = original.views;
        this.contextConfigured = original.contextConfigured;
        this.deployments = original.deployments;
        this.capturedMaterials = capturedMaterials;
        this.memory = original.memory;
        this.memoryAuthorization = original.memoryAuthorization;
        this.memorySources = original.memorySources;
    }

    void deployments(DurableAgentDeploymentSource original) {
        if (deployments != null && deployments != original) throw integrity();
        deployments = Objects.requireNonNull(original);
    }

    private PostgresSessionMemory memory;
    private MemoryAuthorization memoryAuthorization;
    private PostgresMemorySources memorySources;

    /** Installed once before admission; Context and Memory share this selected-result participant. */
    void installMemory(PostgresSessionMemory participant, MemoryAuthorization authorization,
            PostgresMemorySources sources) {
        if (memory != null) throw new IllegalStateException("Memory source participant is already installed");
        memory = Objects.requireNonNull(participant);
        memoryAuthorization = Objects.requireNonNull(authorization);
        memorySources = Objects.requireNonNull(sources);
    }

    private record ContextSourceKey(String commandScope, String commandId)
            implements Comparable<ContextSourceKey> {
        @Override public int compareTo(ContextSourceKey other) {
            int scopeOrder = commandScope.compareTo(other.commandScope);
            return scopeOrder == 0 ? commandId.compareTo(other.commandId) : scopeOrder;
        }
    }
    private record LockedContextSource(Row head, Row work, ContextOperationEvidence evidence) {}

    /**
     * Enumerates immutable source identities, then locks Context rows in complete identity order.
     * The caller supplies inherited Memory sources discovered before obtaining any Memory lock.
     * The returned check never obtains another lock; an expanded closure aborts the transaction.
     */
    PostgresSessionMemory.CurrentSources lockMemorySources(Connection c,
            Collection<PostgresMemorySource> originalSources) throws SQLException {
        return lockContexts(c, null, Set.of(), originalSources).current();
    }

    private record ContextLocks(Map<ContextSourceKey, LockedContextSource> rows,
            PostgresSessionMemory.CurrentSources current) {}
    private ContextLocks lockContexts(Connection c, Row ownHead, Set<String> ownCommands,
            Collection<PostgresMemorySource> originalSources) throws SQLException {
        if (c.getAutoCommit()) throw new IllegalArgumentException("Source locks require the original transaction");
        var accepted = new LinkedHashMap<MemorySourceRef, PostgresMemorySource>();
        var operations = new TreeMap<ContextSourceKey, ContextOperationEvidence>();
        for (String command : ownCommands) {
            Row original=contextHead(c,ownHead,command);
            operations.put(new ContextSourceKey(original.text("command_scope_ref"),command),null);
        }
        for (var source : originalSources) {
            var prior = accepted.putIfAbsent(source.source(), source);
            if (prior != null && !prior.equals(source)) throw integrity();
            for (var operation : source.contextOperations()) {
                var key = new ContextSourceKey(operation.operation().scope(), operation.operation().commandId());
                var old = operations.putIfAbsent(key, operation);
                if (old != null && (old.kind() != operation.kind()
                        || !old.candidateMaterialRef().equals(operation.candidateMaterialRef())
                        || !old.sourceManifestRef().equals(operation.sourceManifestRef()))) throw integrity();
            }
        }
        if (accepted.size() > 256 || operations.size() > 128)
            throw refused("memory.source-closure-capacity");
        var locked = new LinkedHashMap<ContextSourceKey, LockedContextSource>();
        for (var entry : operations.entrySet()) {
            var key = entry.getKey();
            Row sourceHead = ownHead != null && key.commandScope().equals(ownHead.text("command_scope_ref"))
                    ? ownHead : one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND command_scope_ref=?",
                            scope, key.commandScope());
            Row sourceWork = work(c, sourceHead, key.commandId(), true);
            var operation = entry.getValue();
            if (operation != null && (!operation.kind().name().equals(sourceWork.text("kind"))
                    || !("sha256:" + sourceWork.text("candidate_ref")).equals(operation.candidateMaterialRef())
                    || !("sha256:" + sourceWork.text("candidate_source_manifest_ref")).equals(operation.sourceManifestRef())))
                throw integrity();
            locked.put(key, new LockedContextSource(sourceHead, sourceWork, operation));
        }
        var fixedSources = Map.copyOf(accepted);
        var fixedLocks = Map.copyOf(locked);
        PostgresSessionMemory.CurrentSources current = (connection, source, at) -> {
            if (connection != c || !source.equals(fixedSources.get(source.source()))) throw integrity();
            for (var operation : source.contextOperations()) {
                var actual = fixedLocks.get(new ContextSourceKey(operation.operation().scope(), operation.operation().commandId()));
                if (actual == null) throw integrity();
                try { current(connection, actual.head(), actual.work(), at); }
                catch (DurableAgentManagedRuntime.ExecutionRefused invalid) {
                    if (!invalid.reasonCode().equals("context.source-invalidated")
                            && !invalid.reasonCode().equals("context.candidate-expired")) throw invalid;
                    throw PostgresSessionMemory.refused("memory.source-invalidated");
                }
            }
        };
        return new ContextLocks(fixedLocks, current);
    }

    private record SourceLocks(ContextLocks context, PostgresSessionMemory.Locked memory,
            TrustedOwner owner, String knownRefusal) {}
    private SourceLocks lockSources(Connection c, Row head, PostgresManagedRuntime.Origin original,
            StepSourceEvidence evidence, Collection<MemoryClaimVersion> allClaims, Set<String> extraCommands) throws SQLException {
        var commands = new TreeSet<>(closure(c, head, evidence)); commands.addAll(extraCommands);
        if (!ManagedProfileCapabilities.memory(original.invocation.profile())) {
            if (!allClaims.isEmpty()) throw integrity();
            return new SourceLocks(lockContexts(c, head, commands, List.of()), null, null, null);
        }
        if (memory == null || memoryAuthorization == null) throw integrity();
        var actor = original.submit.actor();
        String ownerRef = "sha256:" + head.text("owner_binding_ref");
        var owner = new TrustedOwner(actor, ownerRef, action -> action == TrustedOwner.Action.READ
                && memoryAuthorization.permits(actor, ownerRef, MemoryAuthorization.Access.READ));
        MemoryScopeRef memoryScope = memory.scope(c, owner, original.invocation.sessionRef());
        if (original.submit.request().memory().isPresent()
                && !memoryScope.equals(original.submit.request().memory().orElseThrow().scope())) throw integrity();
        List<PostgresMemorySource> sources = List.of(); String refusal = null;
        try { sources = memory.inspect(c, memoryScope, allClaims).originalSources(); }
        catch (PostgresSessionMemory.Refused denied) { refusal = knownMemoryReason(denied); }
        var contexts = lockContexts(c, head, commands, sources);
        var locked = memory.lock(c, memoryScope);
        return new SourceLocks(contexts, locked, owner, refusal);
    }

    private static String knownMemoryReason(PostgresSessionMemory.Refused denied) {
        String code = denied.code();
        if (!DurableAgentManagedRuntime.ExecutionRefused.reasonCodes().contains(code)) throw denied;
        return code;
    }
    private PostgresSessionMemory.Selection memorySelection(Connection c, SourceLocks locks,
            Collection<MemoryClaimVersion> claims, Instant at, boolean requireUse) throws SQLException {
        if (locks.memory() == null) {
            if (!claims.isEmpty()) throw integrity();
            return null;
        }
        if (locks.knownRefusal() != null) throw refused(locks.knownRefusal());
        if (requireUse && !claims.isEmpty() && (!memoryAuthorization.permits(locks.owner().actor(),
                locks.owner().ownerBindingRef(), MemoryAuthorization.Access.READ)
                || !memoryAuthorization.permits(locks.owner().actor(), locks.owner().ownerBindingRef(),
                        MemoryAuthorization.Access.USE_MEMORY))) throw refused("memory.use-forbidden");
        try { return memory.selection(c, locks.memory(), claims, at, locks.context().current()); }
        catch (PostgresSessionMemory.Refused denied) { throw refused(knownMemoryReason(denied)); }
    }

    private record MemoryPrepared(List<AgentMessage> conversation, StepSourceEvidence evidence,
            List<ResolvedContextItem> items, List<MemoryClaim> explicitClaims) {}
    private MemoryPrepared memoryPrepared(Connection c, Row head, PostgresManagedRuntime.Origin original,
            DurableAgentFrame input, List<AgentMessage> conversation, List<MessageSourceLineage> history,
            List<ContextOperationEvidence> operations, SourceLocks locks, Instant at) throws SQLException {
        if (locks.memory() == null) return new MemoryPrepared(conversation,
                new StepSourceEvidence(List.of(), List.of(), history, List.of(), operations), List.of(), List.of());
        var current = new HashMap<MemoryClaimVersion, Boolean>();
        for (var fact : history) for (var version : fact.claims()) {
            if (current.containsKey(version)) continue;
            try { memorySelection(c, locks, List.of(version), at, true); current.put(version, true); }
            catch (DurableAgentManagedRuntime.ExecutionRefused denied) {
                if (!Set.of("memory.source-invalidated", "memory.use-forbidden", "memory.scope-closed").contains(denied.reasonCode())) throw denied;
                current.put(version, false);
            }
        }
        var safe = new HashMap<MessageId, Boolean>();
        for (var message : conversation) safe.put(message.id(), safeToOmit(c, head, history, conversation, message));
        final SourceHistoryProjection.Result projected;
        try { projected = PostgresMemoryHistory.project(conversation, history,
                version -> Boolean.TRUE.equals(current.get(version)), message -> Boolean.TRUE.equals(safe.get(message.id()))); }
        catch (StepMaterializationException denied) { throw refused(denied.code()); }
        var claims = new LinkedHashSet<MemoryClaimVersion>();
        projected.history().forEach(value -> claims.addAll(value.claims()));
        var explicit = original.submit.request().memory().map(MemoryUse::claims).orElse(List.of());
        claims.addAll(explicit); claims.addAll(summaryClaims(c, head, operations));
        if (claims.size() > 128) throw refused("memory.source-closure-capacity");
        var selected = memorySelection(c, locks, claims, at, true);
        var requested = memorySelection(c, locks, explicit, at, true);
        var items = new ArrayList<ResolvedContextItem>();
        for (var claim : requested.claims()) items.add(new ResolvedContextItem(
                ContributionIdentity.of("memory", claim.version().materialRef()),
                ContextItem.builder(claim.version().materialRef(), memoryText(claim), claim.recordedAt()).build()));
        return new MemoryPrepared(projected.conversation(), new StepSourceEvidence(List.copyOf(claims),
                selected.sources(), projected.history(), projected.omitted(), operations), items, requested.claims());
    }
    private static String memoryText(MemoryClaim claim) {
        return new String(InternalMaterialCodec.encode(MemoryCodec.claim(claim), 1_048_576).bytes(), StandardCharsets.UTF_8);
    }
    private Set<MemoryClaimVersion> summaryClaims(Connection c, Row head,
            List<ContextOperationEvidence> operations) throws SQLException {
        var claims = new LinkedHashSet<MemoryClaimVersion>();
        for (var operation : operations) if (operation.kind() == ContextOperationEvidence.Kind.SUMMARY) {
            var request = (PostgresContextSummaryRequest) views.request(c, head,
                    work(c, head, operation.operation().commandId(), false));
            claims.addAll(request.sourceCut().step().sourceEvidence().claims());
        }
        return claims;
    }
    private boolean safeToOmit(Connection c, Row head, List<MessageSourceLineage> lineage,
            List<AgentMessage> conversation, AgentMessage message) throws SQLException {
        if (message.role() == MessageRole.USER || message.role() == MessageRole.SYSTEM) return false;
        if (message.role() != MessageRole.TOOL && message.toolCalls().isEmpty()) return true;
        AgentMessage proposal = message.role() == MessageRole.TOOL ? conversation.stream()
                .filter(value -> value.toolCalls().stream().anyMatch(call -> message.inResponseTo().filter(call.id()::equals).isPresent()))
                .findFirst().orElse(null) : message;
        if (proposal == null || deployments == null) return false;
        var original = lineage.stream().filter(value -> value.messageId().equals(proposal.id())).findFirst().orElse(null);
        if (original == null) return false;
        var proof = originalProof(c, head, original.materialRef().substring(7));
        var frame = documents(c, head, proof.turnId()).read(proof.sourceFrameRef(), DurableAgentFrame.class);
        var step = DurableStepEvidence.decode(frame.currentStep());
        var deployment = deployments.resolve(new DurableAgentBindingDigest(frame.bindingDigest())).orElseThrow(PostgresContextAdoptions::integrity);
        for (var call : proposal.toolCalls()) {
            var visible = step.findTool(call.toolName()).orElseThrow(PostgresContextAdoptions::integrity);
            if (visible.resolve(deployment).tool().tool().effectKind() != io.github.ohyusu.longo.api.tool.EffectKind.READ_ONLY)
                return false;
            var result = conversation.stream().filter(value -> value.inResponseTo().filter(call.id()::equals).isPresent()).findFirst().orElse(null);
            if (result == null || result.toolResult().isEmpty()
                    || result.toolResult().orElseThrow().outcome() != io.github.ohyusu.longo.api.tool.ToolResult.Outcome.SUCCEEDED) return false;
        }
        return true;
    }

    /** Immutable original dependencies, not a current-use authorization. */
    record MemoryLineage(List<MemoryClaimVersion> claims, List<ContextOperationEvidence> operations,
            List<PostgresMemorySource.Material> retainedMaterials) {
        MemoryLineage {
            claims = List.copyOf(claims);
            operations = List.copyOf(operations);
            retainedMaterials = List.copyOf(retainedMaterials);
        }
    }

    MemoryLineage memoryLineage(Connection c, SessionRef session, DurableAgentFrame frame,
            AgentMessage message) throws SQLException {
        Row head = head(c, session);
        if (frame.invocationHistory() == null
                || !session.sessionId().equals(frame.invocationHistory().sessionId())) throw integrity();
        // Establish the exact accepted message first. Unrelated history read for that lookup is
        // not a dependency of this source and must not be retained as though it were.
        var selected = lineage(c, head, frame, List.of(message), true);
        if (selected.size() != 1) throw PostgresSessionMemory.refused("memory.provenance-unavailable");
        var materials = new LinkedHashMap<String, PostgresMemorySource.Material>();
        var capture = new PostgresContextAdoptions(this, materials);
        var claims = new LinkedHashSet<MemoryClaimVersion>();
        var operations = new LinkedHashMap<CommandRef, ContextOperationEvidence>();
        capture.memoryProof(c, head, selected.get(0).materialRef().substring(7), claims, operations,
                new HashSet<>(), new HashSet<>());
        return new MemoryLineage(List.copyOf(claims), List.copyOf(operations.values()),
                List.copyOf(materials.values()));
    }

    private void memoryProof(Connection c, Row head, String ref, Set<MemoryClaimVersion> claims,
            Map<CommandRef, ContextOperationEvidence> operations, Set<String> visited, Set<String> path)
            throws SQLException {
        if (!path.add(ref)) throw integrity();
        if (!visited.add(ref)) { path.remove(ref); return; }
        if (visited.size() > MAX_STEPS) throw PostgresSessionMemory.refused("memory.source-closure-capacity");
        ResultProof proof = originalProof(c, head, ref);
        if (!proof.allowed() || !"materialize".equals(proof.operation()) || proof.sourceFrameRef() == null)
            throw integrity();
        Row origin=proofHead(c,head,proof);
        var frame = documents(c, origin, proof.turnId()).read(proof.sourceFrameRef(), DurableAgentFrame.class);
        var step = DurableStepEvidence.decode(frame.currentStep());
        memoryEvidence(c, origin, proof.turnId(), step.sourceEvidence(), claims, operations, visited, path);
        path.remove(ref);
    }

    private void memoryEvidence(Connection c, Row head, String turnId, StepSourceEvidence evidence,
            Set<MemoryClaimVersion> claims, Map<CommandRef, ContextOperationEvidence> operations,
            Set<String> visited, Set<String> path) throws SQLException {
        claims.addAll(evidence.claims());
        if (claims.size() > 128) throw PostgresSessionMemory.refused("memory.source-closure-capacity");
        for (ContextOperationEvidence operation : evidence.operations()) {
            if (!operation.operation().scope().equals(head.text("command_scope_ref"))) throw integrity();
            Row adopted = adoption(c, TurnRef.of(SessionRef.of(head.text("command_scope_ref"),
                    head.text("session_id")), turnId));
            if (adopted == null) throw integrity();
            sameOperation(adopted, operation);
            Row work = work(c, head, operation.operation().commandId(), false);
            if (!operation.kind().name().equals(work.text("kind"))
                    || !("sha256:" + work.text("candidate_ref")).equals(operation.candidateMaterialRef())
                    || !("sha256:" + work.text("candidate_source_manifest_ref")).equals(operation.sourceManifestRef()))
                throw integrity();
            ContextOperationEvidence prior = operations.putIfAbsent(operation.operation(), operation);
            if (prior != null && (prior.kind() != operation.kind()
                    || !prior.candidateMaterialRef().equals(operation.candidateMaterialRef())
                    || !prior.sourceManifestRef().equals(operation.sourceManifestRef()))) throw integrity();
            if (operations.size() > 128) throw PostgresSessionMemory.refused("memory.source-closure-capacity");
            for (Row root : rows(c, "SELECT digest,schema_id FROM cfa_durable_material_root "
                    + "WHERE scope_ref=? AND owner_kind='COMMAND' AND owner_id=? AND tenant=? ORDER BY digest",
                    head.text("command_scope_ref"), operation.operation().commandId(), settings.storageNamespaceRef()))
                captureMaterial("sha256:" + root.text("digest"), root.text("schema_id"));
            if (operation.kind() == ContextOperationEvidence.Kind.SUMMARY) {
                var request = (PostgresContextSummaryRequest) views.request(c, head, work);
                var cut = request.sourceCut();
                ResultProof original = originalProof(c, head, cut.selectedProofRef());
                if (!original.allowed() || !original.runId().equals(cut.runId())
                        || !original.inputFrameRef().equals(cut.inputFrameRef())
                        || !Objects.equals(original.sourceFrameRef(), cut.sourceFrameRef())) throw integrity();
                var frame = documents(c, head, original.turnId()).read(cut.sourceFrameRef(), DurableAgentFrame.class);
                if (!DurableStepEvidence.decode(frame.currentStep()).equals(cut.step())) throw integrity();
                memoryProof(c, head, cut.selectedProofRef(), claims, operations, visited, path);
            }
        }
        for (MessageSourceLineage history : evidence.history()) {
            if (!history.current() || !evidence.claims().containsAll(history.claims())) throw integrity();
            memoryProof(c, head, history.materialRef().substring(7), claims, operations, visited, path);
        }
        // Omitted messages are not in the accepted provider context. Following their old sources
        // would reintroduce a revoked dependency that the original projection explicitly removed.
    }

    private void captureMaterial(String ref, String schema) {
        if (capturedMaterials == null) return;
        var material = new PostgresMemorySource.Material(ref, schema);
        var old = capturedMaterials.putIfAbsent(ref, material);
        if (old != null && !old.equals(material)) throw integrity();
        if (capturedMaterials.size() > 8192) throw PostgresSessionMemory.refused("memory.source-closure-capacity");
    }

    /** Immutable envelope keeps the pre-existing eligibility proof rather than replacing its semantics. */
    record ResultProof(int schemaVersion, String schema, String sessionId, String turnId, String runId,
            String effectId, String operation, String inputFrameRef, String observationRef, String resultRef,
            String sourceFrameRef, String executionProofRef, boolean allowed, String reasonCode) {
        ResultProof {
            if (schemaVersion != 1 || !SCHEMA.equals(schema)) throw integrity();
            Objects.requireNonNull(sessionId); Objects.requireNonNull(turnId); UUID.fromString(runId);
            Objects.requireNonNull(effectId); Objects.requireNonNull(operation);
            EvidenceDigests.require(inputFrameRef); EvidenceDigests.require(observationRef); EvidenceDigests.require(resultRef);
            if (sourceFrameRef != null) EvidenceDigests.require(sourceFrameRef);
            if (executionProofRef != null) EvidenceDigests.require(executionProofRef);
            if (allowed != (reasonCode == null) || reasonCode != null && !DurableAgentManagedRuntime.ExecutionRefused.reasonCodes().contains(reasonCode)) throw integrity();
        }
    }
    record Locked(Row head, Map<String, Row> work, DurableAgentFrame sourceFrame, DurableStepEvidence step, SourceLocks sources) {}
    /** Only the message index survives a scan; exact executable evidence stays behind its original content reference. */
    private record StepBinding(int providerTurn, int fromMessage, String proofRef, String sourceFrameRef,
            List<MemoryClaimVersion> claims, boolean sourced) {
        StepBinding { claims = List.copyOf(claims); }
    }
    private record OriginalResult(ResultProof proof, DurableAgentFrame source) {}

    /** SUBMIT freezes an exact original candidate; availability and revision are decided by the future Step. */
    void requireSubmit(Connection c, Row head, ContextUse use) throws SQLException {
        if (!use.preparation().scope().equals(head.text("command_scope_ref")))
            throw fail(SessionAuthorityException.Reason.NOT_FOUND);
        Row work = work(c, head, use.preparation().commandId(), false);
        if (!use.candidateMaterialRef().equals("sha256:" + work.text("candidate_ref"))
                || use.expectedContextRevision() != work.number("expected_context_revision"))
            throw fail(SessionAuthorityException.Reason.NOT_FOUND);
    }

    /** Retains the selected Summary's complete raw input; this does not adopt or reauthorize it. */
    Optional<List<AgentMessage>> summaryInput(Connection c, Row head, ContextUse use) throws SQLException {
        requireSubmit(c, head, use);
        Row work = work(c, head, use.preparation().commandId(), false);
        if ("RETRIEVAL".equals(work.text("kind"))) return Optional.empty();
        if (!"SUMMARY".equals(work.text("kind"))) throw integrity();
        var request = views.request(c, head, work);
        if (!(request instanceof PostgresContextSummaryRequest summary)) throw integrity();
        return Optional.of(originalSummaryInput(c, head, summary.sourceCut()));
    }

    /** This proposal does not mutate context_revision or create an adoption. */
    PreparedSourceContext prepare(Connection c, PostgresManagedRuntime.Origin original, DurableAgentFrame frame,
            String effectId, HarnessStepContext context) throws SQLException {
        Row head = head(c, original.invocation.sessionRef());
        var history = lineage(c, head, frame, context.conversation());
        var operations = new ArrayList<ContextOperationEvidence>();
        Optional<OwnedContextRetrieval> retrieval = Optional.empty();
        Optional<OwnedContextSummary> summary = Optional.empty();
        if (original.submit.request().context().isPresent()) {
            ContextUse use = original.submit.request().context().orElseThrow();
            Row work = work(c, head, use.preparation().commandId(), false);
            Row adopted = adoption(c, original.invocation.turnRef());
            long revision = proposedRevision(head, use, work, adopted);
            MessageId id = MessageId.of("context_" + use.preparation().commandId());
            if ("SUMMARY".equals(work.text("kind"))) {
                var candidate=summaryCandidate(c,head,work);
                var operation=ContextOperationEvidence.of(use.preparation(),use.candidateMaterialRef(),
                        "sha256:"+work.text("candidate_source_manifest_ref"),revision,id,candidate);
                operations.add(operation);summary=Optional.of(new OwnedContextSummary(candidate,operation));
            } else {
                String text = new String(PostgresSessionMaterials.read(c, settings, use.candidateMaterialRef(),
                        "cfa.retrieved-context/1"), StandardCharsets.UTF_8);
                var message = AgentMessage.context(id, text, Map.of());
                var operation = new ContextOperationEvidence(ContextOperationEvidence.Kind.RETRIEVAL,
                        use.preparation(), use.candidateMaterialRef(), "sha256:" + work.text("candidate_source_manifest_ref"),
                        revision, id, SourceMessageDigests.messageDigest(message), List.of());
                operations.add(operation); retrieval = Optional.of(new OwnedContextRetrieval(text, operation));
            }
        }
        var claims = new LinkedHashSet<MemoryClaimVersion>(); history.forEach(value -> claims.addAll(value.claims()));
        original.submit.request().memory().ifPresent(value -> claims.addAll(value.claims()));
        claims.addAll(summaryClaims(c, head, operations));
        var initial = new StepSourceEvidence(List.copyOf(claims), List.of(), history, List.of(), operations);
        var locks = lockSources(c, head, original, initial, claims, Set.of());
        Instant at = now(c);
        var prepared = memoryPrepared(c, head, original, frame, context.conversation(), history, operations, locks, at);
        checkCurrent(c, head, prepared.evidence(), at);
        var projectedContext = HarnessStepContext.builder(context.agentId(), context.runId(), context.turnId(), context.deadline())
                .sessionId(context.sessionId().orElseThrow()).providerTurnNumber(context.providerTurnNumber())
                .conversation(prepared.conversation()).priorUserMessageIds(context.priorUserMessageIds()).cumulativeUsage(context.cumulativeUsage())
                .requestMetadata(context.requestMetadata()).runLimits(context.runLimits()).cancellationToken(context.cancellationToken()).build();
        return new PreparedSourceContext(projectedContext, prepared.items(), prepared.evidence(), summary, retrieval);
    }

    /** Acquire all Context then Memory locks before the caller repeats the original selected-result key. */
    Locked lock(Connection c, PostgresManagedRuntime.Origin original, ResultSelection selection) throws SQLException {
        Row head = head(c, original.invocation.sessionRef());
        var documents = documents(c, head, original.invocation.turnRef().turnId());
        DurableAgentFrame input = documents.read(selection.input().frameRef(), DurableAgentFrame.class);
        DurableAgentFrame source = selection.operation().equals("materialize") ? selection.observed() : input;
        DurableStepEvidence step = source.currentStep().isEmpty() ? null : DurableStepEvidence.decode(source.currentStep());
        var evidence = step == null ? StepSourceEvidence.NONE : step.sourceEvidence();
        var claims = new LinkedHashSet<>(evidence.claims()); var extra = new TreeSet<String>();
        if (selection.operation().equals("materialize")) {
            var history = lineage(c, head, input, messages(input));
            history.forEach(value -> claims.addAll(value.claims()));
            original.submit.request().memory().ifPresent(value -> claims.addAll(value.claims()));
            original.submit.request().context().ifPresent(use -> extra.add(use.preparation().commandId()));
            claims.addAll(summaryClaims(c, head, evidence.operations()));
            // Include omitted ancestors in the lock set; their current validity is not required.
            extra.addAll(closure(c, head, new StepSourceEvidence(List.copyOf(claims), List.of(), history, List.of(), evidence.operations())));
        }
        var locks = lockSources(c, head, original, evidence, claims, extra);
        var own = new LinkedHashMap<String, Row>();
        locks.context().rows().forEach((key, value) -> { if (key.commandScope().equals(head.text("command_scope_ref"))) own.put(key.commandId(), value.work()); });
        return new Locked(head, Map.copyOf(own), source, step, locks);
    }

    void beforeNewInvocation(Connection c, PostgresManagedRuntime.Origin original, DurableAgentFrame frame) throws SQLException {
        if (frame.currentStep().isEmpty()) return;
        Row head = head(c, original.invocation.sessionRef());
        var evidence = DurableStepEvidence.decode(frame.currentStep()).sourceEvidence();
        var locked = lockSources(c, head, original, evidence, evidence.claims(), Set.of());
        Instant at = now(c); requireMemoryEvidence(c, locked, evidence, at);
        checkCurrent(c, head, evidence, at);
        requireDirectAdoption(c, original.invocation.turnRef(), evidence);
    }

    private void requireMemoryEvidence(Connection c, SourceLocks locks, StepSourceEvidence evidence, Instant at) throws SQLException {
        var selected = memorySelection(c, locks, evidence.claims(), at, true);
        if (selected == null) { if (!evidence.sources().isEmpty() || !evidence.omitted().isEmpty()) throw integrity(); }
        else if (!selected.sources().equals(evidence.sources())) throw refused("memory.source-invalidated");
    }

    /** Pure current checks precede selection. Known refusals select a STOP without consuming a revision. */
    Instant requireContribution(Connection c, PostgresManagedRuntime.Origin original, ResultSelection selection, Locked locked) throws SQLException {
        Instant checkedAt = now(c);
        if (!checkedAt.isBefore(selection.observed().deadlineBound())) throw refused("budget.duration");
        DurableStepEvidence step = locked.step();
        if (step == null) return checkedAt;
        requireMemoryEvidence(c, locked.sources(), step.sourceEvidence(), checkedAt);
        checkCurrent(c, locked.head(), step.sourceEvidence(), checkedAt);
        if (selection.operation().equals("materialize")) {
            validateMaterialization(c, locked.head(), original, selection, step, locked.sources(), checkedAt);
            if (!step.sourceEvidence().operations().isEmpty() && adoption(c, original.invocation.turnRef()) == null) {
                String command = step.sourceEvidence().operations().get(0).operation().commandId();
                Row work = locked.work().get(command);
                long count = one(c, "SELECT count(*) AS n FROM cfa_durable_context_adoption WHERE scope_id=? AND session_id=? AND prepare_command_id=?",
                        scope, locked.head().text("session_id"), command).number("n");
                if (count >= views.request(c, locked.head(), work).limits().maxAdoptionsPerPreparation()) throw refused("context.adoption-capacity");
            }
        } else requireDirectAdoption(c, original.invocation.turnRef(), step.sourceEvidence());
        return checkedAt;
    }

    /** Called after all blocking locks and pure checks; result proof and CAS share confirmSelected's transaction. */
    String select(Connection c, PostgresManagedRuntime.Origin original, ResultSelection selection, Locked locked,
            String selected, String executionProofRef, String reasonCode, Instant checkedAt) throws SQLException {
        Row head = locked.head();
        Instant at = checkedAt == null ? now(c) : checkedAt;
        boolean materialize = selection.operation().equals("materialize"), allowed = reasonCode == null;
        DurableStepEvidence step = locked.step();
        var documents = documents(c, head, original.invocation.turnRef().turnId());
        String sourceRef = step == null ? null : documents.save(locked.sourceFrame());
        String proofRef = documents.save(new ResultProof(1, SCHEMA, head.text("session_id"),
                original.invocation.turnRef().turnId(), selection.input().runId(), selection.effectId(), selection.operation(),
                selection.input().frameRef(), selection.observationRef(), selected, sourceRef, executionProofRef, allowed, reasonCode));
        if (allowed && materialize && step != null && !step.sourceEvidence().operations().isEmpty()) {
            var use = original.submit.request().context().orElseThrow(PostgresContextAdoptions::integrity);
            Row prior = adoption(c, original.invocation.turnRef());
            Row work = locked.work().get(use.preparation().commandId());
            long revision = proposedRevision(head, use, work, prior);
            if (prior == null) {
                long count = one(c, "SELECT count(*) AS n FROM cfa_durable_context_adoption WHERE scope_id=? AND session_id=? AND prepare_command_id=?",
                        scope, head.text("session_id"), use.preparation().commandId()).number("n");
                PostgresContextWorkRequest request = views.request(c, head, work);
                if (count >= request.limits().maxAdoptionsPerPreparation()) throw refused("context.adoption-capacity");
                if (update(c, "UPDATE cfa_durable_session_head SET context_revision=context_revision+1,revision=revision+1 "
                        + "WHERE scope_id=? AND session_id=? AND context_revision=?", scope, head.text("session_id"),
                        use.expectedContextRevision()) != 1) throw refused("context.revision-conflict");
                long journal = head.number("revision") + 1;
                update(c, "INSERT INTO cfa_durable_context_adoption(scope_id,session_id,turn_id,run_id,prepare_command_id,"
                        + "candidate_ref,source_manifest_ref,context_revision,adopted_at,step_ref,provider_turn_id,tenant,"
                        + "effect_id,input_frame_ref,observation_ref,result_ref,proof_ref) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        scope, head.text("session_id"), original.invocation.turnRef().turnId(), UUID.fromString(selection.input().runId()),
                        use.preparation().commandId(), use.candidateMaterialRef().substring(7), work.text("candidate_source_manifest_ref"),
                        revision, at, rawStep(step), "dturn_" + DurableBindingIdentities.digest(selection.input().runId() + '\n' + step.providerTurn()).substring(0, 48), settings.storageNamespaceRef(),
                        selection.effectId(), selection.input().frameRef(), selection.observationRef(), selected, proofRef);
                update(c, "UPDATE cfa_durable_context_work SET revision=? WHERE scope_id=? AND session_id=? AND prepare_command_id=?",
                        journal, scope, head.text("session_id"), use.preparation().commandId());
                byte[] fact = JSON.writeValueAsBytes(Map.of("schema", "cfa.context-adopted/1", "turnId", original.invocation.turnRef().turnId(),
                        "preparation", use.preparation().commandId(), "contextRevision", Long.toString(revision), "proofRef", "sha256:" + proofRef));
                update(c, "INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_bytes,fact_digest) VALUES(?,?,?,?,?,?)",
                        scope, head.text("session_id"), journal, "CONTEXT_ADOPTED", fact, sha(fact));
            }
        }
        return proofRef;
    }

    private void validateMaterialization(Connection c, Row head, PostgresManagedRuntime.Origin original,
            ResultSelection selection, DurableStepEvidence step, SourceLocks locks, Instant checkedAt) throws SQLException {
        var documents = documents(c, head, original.invocation.turnRef().turnId());
        DurableAgentFrame input = documents.read(selection.input().frameRef(), DurableAgentFrame.class);
        List<AgentMessage> conversation = messages(input);
        List<MessageSourceLineage> history = lineage(c, head, input, conversation);
        var prepared = memoryPrepared(c, head, original, input, conversation, history,
                step.sourceEvidence().operations(), locks, checkedAt);
        if (!prepared.evidence().equals(step.sourceEvidence())) throw refused("memory.source-invalidated");
        List<ContextOperationEvidence> ops = step.sourceEvidence().operations();
        var use = original.submit.request().context();
        if (use.isEmpty()) { if (!ops.isEmpty()) throw integrity(); }
        else {
            if (ops.size() != 1) throw integrity();
            Row work = work(c, head, use.orElseThrow().preparation().commandId(), false);
            long revision = proposedRevision(head, use.orElseThrow(), work, adoption(c, original.invocation.turnRef()));
            ContextOperationEvidence op = ops.get(0);
            if (!op.operation().equals(use.orElseThrow().preparation()) || !op.candidateMaterialRef().equals(use.orElseThrow().candidateMaterialRef())
                    || op.contextRevision() != revision || !op.sourceManifestRef().equals("sha256:" + work.text("candidate_source_manifest_ref"))) throw integrity();
        }
        // Exact provider request must contain the original complete transcript plus its one owned projection.
        List<AgentMessage> expected = new ArrayList<>(prepared.conversation());
        for (ContextOperationEvidence op : ops) {
            Row work=work(c,head,op.operation().commandId(),false);
            if(op.kind()==ContextOperationEvidence.Kind.SUMMARY){
                var candidate=summaryCandidate(c,head,work);
                var rebuilt=ContextOperationEvidence.of(op.operation(),op.candidateMaterialRef(),op.sourceManifestRef(),
                        op.contextRevision(),op.projectedMessageId(),candidate);
                if(!rebuilt.equals(op))throw integrity();
                expected=candidate.project(expected,op.projectedMessageId(),Map.of());
            }else{
                if(!"RETRIEVAL".equals(work.text("kind")))throw integrity();
                String text = new String(PostgresSessionMaterials.read(c, settings, op.candidateMaterialRef(), "cfa.retrieved-context/1"), StandardCharsets.UTF_8);
                var projected = AgentMessage.context(op.projectedMessageId(), text, Map.of());
                if (!SourceMessageDigests.messageDigest(projected).equals(op.projectedMessageDigest())) throw integrity();
                expected.add(1, projected);
            }
        }
        String providerTurn = "dturn_" + DurableBindingIdentities.digest(selection.input().runId() + '\n' + step.providerTurn()).substring(0, 48);
        int item = 0;
        for (var claim : prepared.explicitClaims()) expected.add(AgentMessage.context(
                MessageId.of("hctx_" + providerTurn + "_" + item++), memoryText(claim),
                Map.of("harness.provider.id", "memory", "harness.provider.revision", claim.version().materialRef())));
        if (!AgentObservationCodec.encodeMessages(expected).equals(AgentObservationCodec.encodeMessages(step.messages()))) throw integrity();
    }

    private void requireDirectAdoption(Connection c, TurnRef turn, StepSourceEvidence evidence) throws SQLException {
        if (evidence.operations().isEmpty()) return;
        if (evidence.operations().size() != 1) throw integrity();
        Row row = adoption(c, turn);
        if (row == null) throw integrity();
        sameOperation(row, evidence.operations().get(0));
    }

    private void checkCurrent(Connection c, Row head, StepSourceEvidence sources, Instant at) throws SQLException {
        for (String command : closure(c, head, sources)) {
            Row origin=contextHead(c,head,command);current(c,origin,work(c,origin,command,false),at);
        }
    }
    private Set<String> closure(Connection c, Row head, StepSourceEvidence sources) throws SQLException {
        Set<String> commands = new TreeSet<>();
        Set<String> visited = new HashSet<>();
        closure(c, head, sources, commands, visited, new HashSet<>());
        return Set.copyOf(commands);
    }
    private void closure(Connection c, Row head, StepSourceEvidence sources, Set<String> commands,
            Set<String> visited, Set<String> path) throws SQLException {
        if (memory == null && (!sources.claims().isEmpty() || !sources.sources().isEmpty() || !sources.omitted().isEmpty())) throw integrity();
        for (ContextOperationEvidence op : sources.operations()) {
            Row operationHead=contextHead(c,head,op.operation().commandId());
            if (!op.operation().scope().equals(operationHead.text("command_scope_ref"))) throw integrity();
            commands.add(op.operation().commandId());
            Row original=work(c,operationHead,op.operation().commandId(),false);
            if(!op.kind().name().equals(original.text("kind")))throw integrity();
            if(op.kind()==ContextOperationEvidence.Kind.SUMMARY){
                String key="summary:"+op.operation().commandId();
                if(path.contains(key))throw integrity();
                if(visited.add(key)){
                    if(visited.size()>MAX_STEPS)throw integrity();
                    var request=(PostgresContextSummaryRequest)views.request(c,operationHead,original);
                    path.add(key);closure(c,operationHead,request.sourceCut().step().sourceEvidence(),commands,visited,path);path.remove(key);
                }
            }
        }
        if (commands.size() > 128) throw integrity();
        for (MessageSourceLineage message : sources.history()) {
            if (memory == null && !message.claims().isEmpty() || !message.current() || message.safeToOmit()
                    || !sources.claims().containsAll(message.claims())) throw integrity();
            String ref = message.materialRef().substring(7);
            if (path.contains(ref)) throw integrity();
            if (!visited.add(ref)) continue;
            if (visited.size() > MAX_STEPS) throw integrity();
            ResultProof proof = originalProof(c, head, ref);
            if (!proof.allowed() || !"materialize".equals(proof.operation()) || proof.sourceFrameRef() == null) throw integrity();
            Row origin=proofHead(c,head,proof);
            DurableAgentFrame source = documents(c, origin, proof.turnId()).read(proof.sourceFrameRef(), DurableAgentFrame.class);
            DurableStepEvidence step = DurableStepEvidence.decode(source.currentStep());
            for (ContextOperationEvidence op : step.sourceEvidence().operations()) {
                Row adopted = adoption(c, TurnRef.of(SessionRef.of(origin.text("command_scope_ref"), origin.text("session_id")), proof.turnId()));
                if (adopted == null) throw integrity(); sameOperation(adopted, op);
            }
            path.add(ref); closure(c, origin, step.sourceEvidence(), commands, visited, path); path.remove(ref);
        }
    }

    /** Exact accepted-fact offsets retain provenance even when its DONE frame cleared currentStep. */
    private record OwnedHistory(Row head,Row fact) {}
    private List<OwnedHistory> historyEmissions(Connection c,Row head,long horizon)throws SQLException {
        if(c.getAutoCommit())throw new IllegalArgumentException("History source reads require the original transaction");
        var result=new ArrayList<OwnedHistory>();long total=0;
        if(horizon>0)for(var prefix:PostgresForkHistory.initial(c,scope,settings,SessionRef.of(head.text("command_scope_ref"),head.text("session_id"))).stream().toList()) {
            for(var fact:prefix.facts())if(fact.kind().equals("EMISSION")) {
                Row source=head(c,fact.source());
                Row original=one(c,"SELECT * FROM cfa_durable_session_fact WHERE scope_id=? AND session_id=? AND position=?",scope,fact.sourceSession(),fact.position());
                if(!fact.runId().equals(original.text("run_id"))||!fact.ref().equals("sha256:"+original.text("digest")))throw integrity();
                total+=original.bytes("payload").length;if(total>MAX_HISTORY_BYTES)throw integrity();
                result.add(new OwnedHistory(source,original));
            }
        }
        try(var statement=c.prepareStatement("SELECT run_id,payload,digest FROM cfa_durable_session_fact WHERE scope_id=? AND session_id=? AND origin_kind='EMISSION' AND position<=? ORDER BY position")) {
            statement.setString(1,scope);statement.setString(2,head.text("session_id"));statement.setLong(3,horizon);
            statement.setFetchSize(1);
            try(var rows=statement.executeQuery()) {
                while(rows.next()) {
                    byte[] payload=rows.getBytes("payload");
                    total+=payload.length;if(total>MAX_HISTORY_BYTES)throw integrity();
                    result.add(new OwnedHistory(head,new Row(Map.of("run_id",rows.getObject("run_id"),
                            "payload",payload,"digest",rows.getString("digest")))));
                }
            }
        }
        return List.copyOf(result);
    }    private boolean inheritedRun(Connection c,Row head,String sourceSession,String run)throws SQLException {
        if(head.text("session_id").equals(sourceSession))return true;
        var original=PostgresForkHistory.initial(c,scope,settings,SessionRef.of(head.text("command_scope_ref"),head.text("session_id")));
        return original.isPresent()&&original.orElseThrow().facts().stream().anyMatch(f->f.sourceSession().equals(sourceSession)&&f.runId().equals(run));
    }
    private Row proofHead(Connection c,Row head,ResultProof proof)throws SQLException {
        if(!inheritedRun(c,head,proof.sessionId(),proof.runId()))throw integrity();
        return one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",scope,proof.sessionId());
    }
    private Row contextHead(Connection c,Row head,String command)throws SQLException {
        Row source=one(c,"SELECT h.* FROM cfa_durable_session_head h JOIN cfa_durable_context_work w USING(scope_id,session_id) WHERE h.scope_id=? AND w.prepare_command_id=?",scope,command);
        if(!source.text("session_id").equals(head.text("session_id"))) {
            var prefix=PostgresForkHistory.initial(c,scope,settings,SessionRef.of(head.text("command_scope_ref"),head.text("session_id")));
            if(prefix.isEmpty()||prefix.orElseThrow().facts().stream().noneMatch(f->f.sourceSession().equals(source.text("session_id"))))throw integrity();
        }
        return source;
    }
    /** Admission rechecks the complete inherited proof closure using the actual installed source participants. */
    void requireForkSources(Connection c,Row source,PostgresForkHistory.Snapshot snapshot,
            io.github.ohyusu.longo.api.profile.EffectiveProfile target,TrustedOwner owner)throws SQLException {
        var originalCreate=one(c,"SELECT intent_bytes,intent_digest FROM cfa_durable_command WHERE command_id=?",source.text("create_command_id"));
        if(!sha(originalCreate.bytes("intent_bytes")).equals(originalCreate.text("intent_digest")))throw integrity();
        var actor=JSON.readTree(originalCreate.bytes("intent_bytes")).path("actor");
        if(!owner.actor().issuerId().equals(actor.path("issuerId").asString())||!owner.actor().subjectId().equals(actor.path("subjectId").asString())||!owner.actor().kind().name().equals(actor.path("kind").asString()))throw fail(SessionAuthorityException.Reason.UNAUTHORIZED);
        var commands=new TreeMap<ContextSourceKey,ContextOperationEvidence>();
        var claims=new LinkedHashSet<MemoryClaimVersion>();var seen=new HashSet<String>();
        for(var fact:snapshot.facts())if(fact.kind().equals("EMISSION")&&seen.add(fact.runId())) {
            Row origin=head(c,fact.source());
            for(StepBinding step:steps(c,origin,fact.runId())) {
                var selectedSource=originalResult(c,origin,step.proofRef());
                var evidence=sourceStep(selectedSource,step).sourceEvidence();claims.addAll(evidence.claims());
                for(String command:closure(c,origin,evidence)) {
                    Row original=contextHead(c,origin,command);var key=new ContextSourceKey(original.text("command_scope_ref"),command);
                    commands.putIfAbsent(key,null);
                }
            }
        }
        if(!commands.isEmpty()&&!ManagedProfileCapabilities.context(target)||!claims.isEmpty()&&!ManagedProfileCapabilities.memory(target))throw fail(SessionAuthorityException.Reason.UNSUPPORTED);
        if(!commands.isEmpty()&&!contextConfigured||!claims.isEmpty()&&(memory==null||memoryAuthorization==null))throw fail(SessionAuthorityException.Reason.UNSUPPORTED);
        List<PostgresMemorySource> originals=List.of();PostgresSessionMemory.Locked memoryLock=null;MemoryScopeRef memoryScope=null;
        if(!claims.isEmpty()) {
            owner.require(TrustedOwner.Action.USE_MEMORY);
            if(!memoryAuthorization.permits(owner.actor(),owner.ownerBindingRef(),MemoryAuthorization.Access.READ)||!memoryAuthorization.permits(owner.actor(),owner.ownerBindingRef(),MemoryAuthorization.Access.USE_MEMORY))throw fail(SessionAuthorityException.Reason.UNAUTHORIZED);
            memoryScope=memory.scope(c,owner,SessionRef.of(source.text("command_scope_ref"),source.text("session_id")));
            originals=memory.inspect(c,memoryScope,claims).originalSources();
        }
        // Materialize the same complete sorted Context universe before obtaining the shared Memory lock.
        var all=new ArrayList<PostgresMemorySource>(originals);
        var lockedContexts=new LinkedHashMap<ContextSourceKey,LockedContextSource>();
        for(var original:originals)for(var operation:original.contextOperations())commands.put(new ContextSourceKey(operation.operation().scope(),operation.operation().commandId()),operation);
        if(commands.size()>128)throw fail(SessionAuthorityException.Reason.CAPACITY_EXCEEDED);
        for(var entry:commands.entrySet()) {
            Row original=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND command_scope_ref=?",scope,entry.getKey().commandScope());
            Row work=work(c,original,entry.getKey().commandId(),true);current(c,original,work,now(c));
            lockedContexts.put(entry.getKey(),new LockedContextSource(original,work,entry.getValue()));
        }
        if(memoryScope!=null) {
            memoryLock=memory.lock(c,memoryScope);
            final var authorized=List.copyOf(originals);
            memory.selection(c,memoryLock,claims,now(c),(connection,original,at)->{
                if(connection!=c||!authorized.contains(original))throw integrity();
                for(var operation:original.contextOperations()) {
                    var locked=lockedContexts.get(new ContextSourceKey(operation.operation().scope(),operation.operation().commandId()));
                    if(locked==null)throw integrity();current(c,locked.head(),locked.work(),at);
                }
            });
        }
    }

    private List<MessageSourceLineage> lineage(Connection c, Row head, DurableAgentFrame frame,
            List<AgentMessage> conversation) throws SQLException {
        var originalProfile = receipt(one(c, "SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",
                scope, head.text("create_command_id"))).effectiveProfile();
        if (!digest(originalProfile.digest()).equals(head.text("profile_ref"))) throw integrity();
        return lineage(c, head, frame, conversation, originalProfile.value().limits().memory().isPresent());
    }

    private List<MessageSourceLineage> lineage(Connection c, Row head, DurableAgentFrame frame,
            List<AgentMessage> conversation, boolean complete) throws SQLException {
        Map<MessageId, String> sources = new HashMap<>();
        Map<MessageId, String> identities = new HashMap<>();
        Map<String, List<MemoryClaimVersion>> inherited = new HashMap<>();
        Map<String, List<StepBinding>> bindings = new HashMap<>();
        for (OwnedHistory owned : historyEmissions(c,head,frame.invocationHistory().snapshotHead())) {
            Row fact=owned.fact();Row originalHead=owned.head();
            byte[] envelope = fact.bytes("payload");
            if (!sha(envelope).equals(fact.text("digest"))) throw integrity();
            Map<String, Object> accepted = JSON.readValue(DurableStore.Envelope.fromStoredBytes(envelope).payload(), Map.class);
            String run = AgentObservationCodec.text(accepted, "runId");
            if (!run.equals(fact.text("run_id"))) throw integrity();
            String frameRef = AgentObservationCodec.text(accepted, "sourceFrame");
            DurableAgentFrame source = documents(c, originalHead, frame.agentRunId()).read(frameRef, DurableAgentFrame.class);
            if (!source.agentRunId().equals(run)) throw integrity();
            List<AgentMessage> original = messages(source);
            List<?> encoded = (List<?>) accepted.get("messages");
            List<AgentMessage> delta = encoded.isEmpty() ? List.of() : AgentObservationCodec.decodeMessages(encoded);
            int from = Math.toIntExact(AgentObservationCodec.longValue(accepted.get("fromMessage"), "fromMessage"));
            int to = Math.toIntExact(AgentObservationCodec.longValue(accepted.get("toMessage"), "toMessage"));
            if (from < 1 || to != from + delta.size() || to > original.size()
                    || !AgentObservationCodec.encodeMessages(original.subList(from, to)).equals(AgentObservationCodec.encodeMessages(delta))) throw integrity();
            List<StepBinding> steps = bindings.get(run);
            if (steps == null) { steps = steps(c, originalHead, run); bindings.put(run, steps); }
            for (StepBinding step : steps) inherited.put(step.proofRef(), step.claims());
            for (int i = 0; i < delta.size(); i++) bindMessage(delta.get(i), from + i, steps, sources, identities, complete);
        }
        // The current Run may have committed causal messages not yet emitted into Session history.
        List<StepBinding> own = steps(c, head, frame.agentRunId());
        List<AgentMessage> nativeMessages = messages(frame);
        int initial = own.isEmpty() ? nativeMessages.size() : own.get(0).fromMessage();
        for (StepBinding step : own) inherited.put(step.proofRef(), step.claims());
        for (int i = initial; i < nativeMessages.size(); i++) bindMessage(nativeMessages.get(i), i, own, sources, identities, complete);
        var result = new ArrayList<MessageSourceLineage>();
        for (AgentMessage message : conversation) {
            String proof = sources.get(message.id());
            if (proof == null) {
                if (complete && (message.role() == MessageRole.ASSISTANT || message.role() == MessageRole.TOOL))
                    throw integrity();
                continue;
            }
            String digest = SourceMessageDigests.messageDigest(message);
            if (!digest.equals(identities.get(message.id()))) throw integrity();
            result.add(new MessageSourceLineage(message.id(), digest, "sha256:" + proof,
                    complete ? inherited.getOrDefault(proof, List.of()) : List.of(), true, false));
        }
        return List.copyOf(result);
    }

    private static void bindMessage(AgentMessage message, int index, List<StepBinding> steps,
            Map<MessageId, String> sources, Map<MessageId, String> identities) {
        bindMessage(message, index, steps, sources, identities, false);
    }

    /** A Memory-enabled history needs proof of independence as well as proof of dependency. */
    private static void bindMessage(AgentMessage message, int index, List<StepBinding> steps,
            Map<MessageId, String> sources, Map<MessageId, String> identities, boolean complete) {
        StepBinding selected = null;
        for (StepBinding step : steps) if (step.fromMessage() <= index && (selected == null || step.providerTurn() > selected.providerTurn())) selected = step;
        if (selected == null) {
            if (complete && (message.role() == MessageRole.ASSISTANT || message.role() == MessageRole.TOOL)) throw integrity();
            return;
        }
        if (!complete && !selected.sourced()) return;
        if (message.role() == MessageRole.USER || message.role() == MessageRole.SYSTEM) throw integrity();
        String digest = SourceMessageDigests.messageDigest(message);
        String old = identities.putIfAbsent(message.id(), digest);
        if (old != null && !old.equals(digest)) throw integrity();
        String prior = sources.putIfAbsent(message.id(), selected.proofRef());
        if (prior != null && !prior.equals(selected.proofRef())) throw integrity();
    }

    private List<StepBinding> steps(Connection c, Row head, String run) throws SQLException {
        var result = new ArrayList<StepBinding>();
        var seen = new HashSet<Integer>();
        List<Row> receipts = rows(c, "SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND operation='materialize:result' ORDER BY effect_id LIMIT ?",
                settings.storageNamespaceRef(), run, MAX_STEPS + 1);
        if (receipts.size() > MAX_STEPS) throw integrity();
        for (Row receipt : receipts) {
            if (receipt.text("adoption_ref") == null) continue; // original pre-Context materializations carry no Context sources
            Row turn = one(c, "SELECT t.turn_id,h.profile_ref FROM cfa_durable_submission t JOIN cfa_durable_session_head h ON h.scope_id=t.scope_id AND h.session_id=t.session_id "
                    + "WHERE t.scope_id=? AND t.session_id=? AND t.run_id=?", scope, head.text("session_id"), UUID.fromString(run));
            var documents = documents(c, head, turn.text("turn_id"));
            OriginalResult original = originalResult(c, head, receipt.text("adoption_ref"));
            ResultProof proof = original.proof();
            if (!proof.allowed() || proof.sourceFrameRef() == null) continue;
            DurableAgentFrame input = documents.read(proof.inputFrameRef(), DurableAgentFrame.class);
            DurableAgentFrame observed = original.source();
            DurableStepEvidence step = DurableStepEvidence.decode(observed.currentStep());
            if (!seen.add(step.providerTurn()) || !input.agentRunId().equals(run) || !observed.agentRunId().equals(run)) throw integrity();
            result.add(new StepBinding(step.providerTurn(), messages(input).size(), receipt.text("adoption_ref"),
                    proof.sourceFrameRef(), step.sourceEvidence().claims(), !step.sourceEvidence().isEmpty()));
        }
        result.sort(Comparator.comparingInt(StepBinding::providerTurn));
        int count = -1;
        for (StepBinding step : result) { if (step.fromMessage() < count) throw integrity(); count = step.fromMessage(); }
        return List.copyOf(result);
    }

    /** Checks exact selected Step ancestry before allowing an unsupported source-transfer boundary. */
    void requireChildSourceFree(Connection c,SessionRef session,TurnRef parent)throws SQLException {
        if(!parent.sessionRef().equals(session))throw integrity();
        Row head=head(c,session);
        Row turn=one(c,"SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",scope,session.sessionId(),parent.turnId());
        Row command=one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",scope,turn.text("submit_command_id"));
        byte[] originalBytes=command.bytes("intent_bytes");
        if(!sha(originalBytes).equals(command.text("intent_digest")))throw integrity();
        Map<?,?> body=JSON.readValue(originalBytes,Map.class);Map<?,?> actor=(Map<?,?>)body.get("actor");
        var identity=new io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor((String)actor.get("issuerId"),(String)actor.get("subjectId"),io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind.valueOf((String)actor.get("kind")));
        var decoded=io.github.ohyusu.longo.protocol.decode.SelectedCommandReader.forVersion(command.text("intent_schema")).read(
                io.github.ohyusu.longo.protocol.json.StrictJsonReader.read(PostgresSessionMaterials.canonical(body.get("request")),1_048_576),
                new io.github.ohyusu.longo.protocol.decode.CommandReadContext.Submit(session,identity,Optional.empty()));
        if(!Arrays.equals(decoded.canonicalIntent().bytes(),originalBytes))throw integrity();
        var submit=(io.github.ohyusu.longo.api.wire.CommandIntentInput.Submit)decoded.input();
        if(submit.request().memory().isPresent()||submit.request().context().isPresent())throw fail(SessionAuthorityException.Reason.UNSUPPORTED);
        var profile=receipt(one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",scope,head.text("create_command_id"))).effectiveProfile();
        if(!digest(profile.digest()).equals(head.text("profile_ref")))throw integrity();
        if(profile.value().limits().memory().isEmpty()&&profile.value().limits().context().isEmpty())return;
        List<StepBinding> selected=turn.text("run_id")==null?List.of():steps(c,head,turn.text("run_id"));
        if(selected.isEmpty()){
            // A fresh source-free conversation is provable without a Step. Existing derived
            // history cannot be guessed from the capability or the caller's history selection.
            if(historyEmissions(c,head,head.number("head_position")).isEmpty())return;
            throw fail(SessionAuthorityException.Reason.UNSUPPORTED);
        }
        StepBinding latest=selected.get(selected.size()-1);OriginalResult original=originalResult(c,head,latest.proofRef());
        ResultProof proof=original.proof();var step=sourceStep(original,latest);
        if(!proof.runId().equals(turn.text("run_id")))throw integrity();
        var docs=documents(c,head,parent.turnId());var input=docs.read(proof.inputFrameRef(),DurableAgentFrame.class);
        var observed=original.source();
        if(!input.agentRunId().equals(turn.text("run_id"))||!observed.agentRunId().equals(turn.text("run_id")))throw integrity();
        var evidence=step.sourceEvidence();var history=lineage(c,head,input,retainedPrefix(messages(input),evidence));
        if(!history.equals(evidence.history()))throw integrity();
        requireHistoricalMemory(c,head,evidence);
        var operations=closure(c,head,evidence);
        if(!evidence.claims().isEmpty()||history.stream().anyMatch(v->!v.claims().isEmpty())||!operations.isEmpty())
            throw fail(SessionAuthorityException.Reason.UNSUPPORTED);
    }

    record SummarySource(PostgresContextSourceCut cut,DurableAgentFrame frame) {}
    SummarySource summarySource(Connection c,Row head,String run) throws SQLException {
        List<StepBinding> selected=steps(c,head,run);
        if(selected.isEmpty())throw fail(SessionAuthorityException.Reason.TARGET_TERMINAL);
        StepBinding latest=selected.get(selected.size()-1);
        OriginalResult original=originalResult(c,head,latest.proofRef());
        ResultProof proof=original.proof();DurableStepEvidence step=sourceStep(original,latest);
        if(!proof.runId().equals(run))throw integrity();
        var documents=documents(c,head,proof.turnId());
        DurableAgentFrame input=documents.read(proof.inputFrameRef(),DurableAgentFrame.class);
        DurableAgentFrame source=original.source();
        if(!input.agentRunId().equals(run)||!source.agentRunId().equals(run)||source.done()
                ||!source.bindingDigest().equals(input.bindingDigest()))throw integrity();
        var prefix=retainedPrefix(messages(input),step.sourceEvidence());
        if(!lineage(c,head,input,prefix).equals(step.sourceEvidence().history()))throw integrity();
        requireHistoricalMemory(c,head,step.sourceEvidence());
        checkCurrent(c,head,step.sourceEvidence(),now(c));
        return new SummarySource(new PostgresContextSourceCut(1,run,source.bindingDigest(),proof.inputFrameRef(),
                proof.sourceFrameRef(),latest.proofRef(),AgentObservationCodec.encodeMessages(prefix),step.encode(),
                source.runLimits(),source.deadlineBound()),source);
    }
    void requireCurrentSources(Connection c,Row head,PostgresContextSourceCut cut,Instant at)throws SQLException{
        originalSummaryInput(c, head, cut);
        requireHistoricalMemory(c,head,cut.step().sourceEvidence());
        checkCurrent(c,head,cut.step().sourceEvidence(),now(c));
    }

    private List<AgentMessage> originalSummaryInput(Connection c, Row head, PostgresContextSourceCut cut)
            throws SQLException {
        ResultProof proof = originalProof(c, head, cut.selectedProofRef());
        if (!proof.runId().equals(cut.runId()) || !proof.inputFrameRef().equals(cut.inputFrameRef())
                || !Objects.equals(proof.sourceFrameRef(), cut.sourceFrameRef()) || !proof.allowed()) throw integrity();
        var documents = documents(c, head, proof.turnId());
        var input = documents.read(cut.inputFrameRef(), DurableAgentFrame.class);
        var source = documents.read(cut.sourceFrameRef(), DurableAgentFrame.class);
        var raw = messages(input);
        if (!input.agentRunId().equals(cut.runId()) || !source.agentRunId().equals(cut.runId())
                || !input.bindingDigest().equals(cut.bindingDigest())
                || !source.bindingDigest().equals(cut.bindingDigest())
                || !sameRunLimits(source.runLimits(), cut.runLimits())
                || !source.deadlineBound().equals(cut.runDeadline())
                || !DurableStepEvidence.decode(source.currentStep()).equals(cut.step())
                || !AgentObservationCodec.encodeMessages(retainedPrefix(raw, cut.step().sourceEvidence()))
                        .equals(cut.canonicalPrefix())) throw integrity();
        return List.copyOf(raw);
    }
    /** Reuses the already selected projection without consulting a later current-use decision. */
    private static List<AgentMessage> retainedPrefix(List<AgentMessage> original, StepSourceEvidence evidence) {
        var omitted = new HashMap<MessageId, OmittedSourceMessage>();
        for (var fact : evidence.omitted()) if (omitted.putIfAbsent(fact.messageId(), fact) != null) throw integrity();
        var retained = new ArrayList<AgentMessage>();
        for (var message : original) {
            var fact = omitted.remove(message.id());
            if (fact == null) retained.add(message);
            else if (message.role() == MessageRole.USER || message.role() == MessageRole.SYSTEM
                    || !fact.messageDigest().equals(SourceMessageDigests.messageDigest(message))) throw integrity();
        }
        if (!omitted.isEmpty()) throw integrity();
        return List.copyOf(retained);
    }

    private void requireHistoricalMemory(Connection c, Row head, StepSourceEvidence evidence) throws SQLException {
        if (evidence.claims().isEmpty()) {
            if (!evidence.sources().isEmpty()) throw integrity();
            return;
        }
        if (memory == null || memoryAuthorization == null) throw integrity();
        Row create = one(c, "SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",
                scope, head.text("create_command_id"));
        byte[] bytes = create.bytes("intent_bytes");
        if (!sha(bytes).equals(create.text("intent_digest"))
                || !head.text("owner_binding_ref").equals(create.text("trusted_context_ref"))) throw integrity();
        var intent = JSON.readTree(bytes);
        var actor = new io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor(
                intent.path("actor").path("issuerId").asString(), intent.path("actor").path("subjectId").asString(),
                io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind.valueOf(intent.path("actor").path("kind").asString()));
        String ownerRef = "sha256:" + head.text("owner_binding_ref");
        var owner = new TrustedOwner(actor, ownerRef, action -> action == TrustedOwner.Action.READ
                && memoryAuthorization.permits(actor, ownerRef, MemoryAuthorization.Access.READ));
        var memoryScope = memory.scope(c, owner, SessionRef.of(head.text("command_scope_ref"), head.text("session_id")));
        try {
            var sources = memory.inspect(c, memoryScope, evidence.claims()).originalSources();
            var contexts = lockContexts(c, head, closure(c, head, evidence), sources);
            var locked = memory.lock(c, memoryScope);
            requireMemoryEvidence(c, new SourceLocks(contexts, locked, owner, null), evidence, now(c));
        } catch (PostgresSessionMemory.Refused denied) { throw refused(knownMemoryReason(denied)); }
    }

    // Persisted frame numbers may decode as Integer while the typed limit codec emits Long.
    // Compare the complete strict typed representation; no original limit is omitted or widened.
    static boolean sameRunLimits(Map<String,Object> original,Map<String,Object> frozen) {
        return AgentRunLimitsCodec.encode(
                AgentRunLimitsCodec.decode(original)).equals(frozen);
    }

    private ContextSummaryCandidate summaryCandidate(Connection c,Row head,Row work)throws SQLException{
        var request=(PostgresContextSummaryRequest)views.request(c,head,work);
        var material=JSON.readTree(PostgresSessionMaterials.read(c,settings,"sha256:"+work.text("candidate_ref"),"cfa.context-summary/1"));
        if(!"cfa.context-summary/1".equals(material.path("schema").asString())
                ||!("sha256:"+work.text("source_manifest_ref")).equals(material.path("sourceManifestRef").asString()))throw integrity();
        return ContextSummaryCandidate.fromResponse(request.sourceCut().prefix(),ModelResponse.completed(
                AgentMessage.assistant(MessageId.of("retained_summary_"+request.commandId()),material.path("summary").asString(),List.of())),request.maxSummaryCharacters());
    }

    /** Historical identity only; no current clock or source predicate may override this original receipt. */
    ResultProof verify(Connection c, PostgresManagedRuntime.Origin original, DurableAgentContinuation input,
            String effectId, String operation, String resultRef, String proofRef) throws SQLException {
        Row head = head(c, original.invocation.sessionRef());
        ResultProof proof = documents(c, head, original.invocation.turnRef().turnId()).read(proofRef, ResultProof.class);
        checkProof(proof, head.text("session_id"), input.runId(), effectId, operation, input.frameRef(), resultRef);
        if (!proof.turnId().equals(original.invocation.turnRef().turnId())) throw integrity();
        Row observation = one(c, "SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation=?",
                settings.storageNamespaceRef(), input.runId(), effectId, operation);
        if (!observation.text("result_digest").equals(proof.observationRef()) || !observation.text("request_digest").equals(input.frameRef())) throw integrity();
        return proof;
    }
    private ResultProof originalProof(Connection c, Row head, String ref) throws SQLException {
        return originalResult(c, head, ref).proof();
    }
    /** Reuses only this call's verified source; no decoded Frame crosses the Step-index boundary. */
    private OriginalResult originalResult(Connection c, Row head, String ref) throws SQLException {
        List<Row> receipts = rows(c, "SELECT * FROM cfa_durable_receipt WHERE tenant=? AND adoption_ref=? AND operation='materialize:result' LIMIT 2",
                settings.storageNamespaceRef(), ref);
        if (receipts.size() != 1) throw integrity();
        Row r = receipts.get(0);
        Row original=one(c,"SELECT h.* FROM cfa_durable_session_head h JOIN cfa_durable_submission t USING(scope_id,session_id) WHERE h.scope_id=? AND t.run_id=?",scope,UUID.fromString(r.text("run_id")));
        if(!inheritedRun(c,head,original.text("session_id"),r.text("run_id")))throw integrity();
        head=original;
        ResultProof proof = documents(c, head, head.text("session_id")).read(ref, ResultProof.class);
        checkProof(proof, head.text("session_id"), r.text("run_id"), r.text("effect_id"), "materialize", r.text("request_digest"), r.text("result_digest"));
        Row turn = one(c, "SELECT turn_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND run_id=?",
                scope, head.text("session_id"), UUID.fromString(proof.runId()));
        if (!turn.text("turn_id").equals(proof.turnId())) throw integrity();
        Row observation = one(c, "SELECT * FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='materialize'",
                settings.storageNamespaceRef(), proof.runId(), proof.effectId());
        if (!observation.text("request_digest").equals(proof.inputFrameRef()) || !observation.text("result_digest").equals(proof.observationRef())) throw integrity();
        DurableAgentFrame source = null;
        if (proof.allowed() && proof.sourceFrameRef() != null) {
            var documents = documents(c, head, proof.turnId());
            var observed = documents.read(proof.observationRef(), DurableAgentProcessActions.Observation.class).frame();
            source = documents.read(proof.sourceFrameRef(), DurableAgentFrame.class);
            var selected = documents.read(proof.resultRef(), DurableAgentContinuation.class);
            var selectedFrame = documents.read(selected.frameRef(), DurableAgentFrame.class);
            if (!source.equals(observed) || !source.equals(selectedFrame) || !selected.runId().equals(proof.runId())) throw integrity();
        }
        return new OriginalResult(proof, source);
    }
    private static DurableStepEvidence sourceStep(OriginalResult original, StepBinding binding) {
        ResultProof proof = original.proof();
        if (!proof.allowed() || !binding.sourceFrameRef().equals(proof.sourceFrameRef()) || original.source() == null
                || !proof.runId().equals(original.source().agentRunId())) throw integrity();
        DurableStepEvidence step = DurableStepEvidence.decode(original.source().currentStep());
        if (step.providerTurn() != binding.providerTurn() || !step.sourceEvidence().claims().equals(binding.claims())
                || !step.sourceEvidence().isEmpty() != binding.sourced()) throw integrity();
        return step;
    }
    private static void checkProof(ResultProof proof, String session, String run, String effect, String operation, String input, String result) {
        if (!proof.sessionId().equals(session) || !proof.runId().equals(run) || !proof.effectId().equals(effect)
                || !proof.operation().equals(operation) || !proof.inputFrameRef().equals(input) || !proof.resultRef().equals(result)) throw integrity();
    }
    private static void sameOperation(Row adoption, ContextOperationEvidence op) {
        if (!adoption.text("prepare_command_id").equals(op.operation().commandId())
                || !("sha256:" + adoption.text("candidate_ref")).equals(op.candidateMaterialRef())
                || !("sha256:" + adoption.text("source_manifest_ref")).equals(op.sourceManifestRef())
                || adoption.number("context_revision") != op.contextRevision()) throw integrity();
    }
    private long proposedRevision(Row head, ContextUse use, Row work, Row adopted) {
        if (!use.preparation().scope().equals(head.text("command_scope_ref"))
                || !use.candidateMaterialRef().equals("sha256:" + work.text("candidate_ref"))
                || !use.preparation().commandId().equals(work.text("prepare_command_id"))
                || use.expectedContextRevision() != work.number("expected_context_revision")) throw refused("context.selection-mismatch");
        if (adopted != null) {
            if (!adopted.text("prepare_command_id").equals(use.preparation().commandId())
                    || !use.candidateMaterialRef().equals("sha256:" + adopted.text("candidate_ref"))) throw integrity();
            return adopted.number("context_revision");
        }
        if (head.number("context_revision") != use.expectedContextRevision()) throw refused("context.revision-conflict");
        return Math.addExact(use.expectedContextRevision(), 1);
    }
    private void current(Connection c, Row head, Row work, Instant at) throws SQLException {
        if (!contextConfigured) throw refused("context.source-invalidated");
        if (!"SUCCEEDED".equals(work.text("execution")) || work.value("cancel_command_id") != null
                || work.text("candidate_ref") == null) throw refused("context.source-invalidated");
        if (!at.isBefore(work.instant("candidate_expires_at"))) throw refused("context.candidate-expired");
        PostgresContextWorkRequest request = views.request(c, head, work);
        if (!views.current(c, head, work, request, at)) throw refused("context.source-invalidated");
    }
    private Row head(Connection c, SessionRef session) throws SQLException {
        Row head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?", scope, session.sessionId());
        if (!session.scope().equals(head.text("command_scope_ref"))) throw integrity();
        return head;
    }
    private Row work(Connection c, Row head, String command, boolean lock) throws SQLException {
        return one(c, "SELECT * FROM cfa_durable_context_work WHERE scope_id=? AND session_id=? AND prepare_command_id=?" + (lock ? " FOR UPDATE" : ""),
                scope, head.text("session_id"), command);
    }
    private Row adoption(Connection c, TurnRef turn) throws SQLException {
        List<Row> rows = rows(c, "SELECT * FROM cfa_durable_context_adoption WHERE scope_id=? AND session_id=? AND turn_id=?",
                scope, turn.sessionRef().sessionId(), turn.turnId());
        return rows.isEmpty() ? null : rows.get(0);
    }
    private EvidenceDocuments documents(Connection c, Row head, String turn) throws SQLException {
        var original = new PostgresContextEvidence(c, settings, head.text("command_scope_ref"), "TURN", turn);
        if (capturedMaterials == null) return new EvidenceDocuments(original);
        return new EvidenceDocuments(new DurableEvidenceStore() {
            @Override public void put(String digest, byte[] content) { throw integrity(); }
            @Override public byte[] get(String digest) {
                byte[] bytes = original.get(digest);
                captureMaterial("sha256:" + digest, PostgresMaterialStorage.RUNTIME_SCHEMA);
                return bytes;
            }
            @Override public Optional<String> receipt(String run, String effect, String operation, String request) {
                return original.receipt(run, effect, operation, request);
            }
            @Override public void confirm(String run, String effect, String operation, String request, String result) {
                throw integrity();
            }
        });
    }
    static List<ContextWorkResponse.Adoption> observations(Connection c, String scope, SessionRef session, String command) throws SQLException {
        var result = new ArrayList<ContextWorkResponse.Adoption>();
        for (Row row : rows(c, "SELECT * FROM cfa_durable_context_adoption WHERE scope_id=? AND session_id=? AND prepare_command_id=? ORDER BY context_revision",
                scope, session.sessionId(), command)) result.add(new ContextWorkResponse.Adoption(TurnRef.of(session, row.text("turn_id")),
                        RunId.of(row.text("run_id")), TurnId.of(row.text("provider_turn_id")), "sha256:" + row.text("step_ref"),
                        row.number("context_revision"), row.instant("adopted_at")));
        return List.copyOf(result);
    }
    private static List<AgentMessage> messages(DurableAgentFrame frame) {
        return AgentObservationCodec.decodeMessages(frame.agentState().get("messages"));
    }
    private static String rawStep(DurableStepEvidence step) { return step.stepDigest().startsWith("sha256:") ? step.stepDigest().substring(7) : step.stepDigest(); }
    private static IllegalStateException integrity() { return new IllegalStateException("Context original provenance mismatch"); }
    private static DurableAgentManagedRuntime.ExecutionRefused refused(String code) {
        return new DurableAgentManagedRuntime.ExecutionRefused(code);
    }
}
