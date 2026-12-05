package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.durable.admission.DurableToolApprovalDecision;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import java.util.TreeSet;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.SelectedCommandReader;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.session.EffectObservation.DispatchKnowledge;
import io.github.ohyusu.longo.api.session.EffectObservation.EffectKind;
import io.github.ohyusu.longo.api.session.EffectObservation.EffectKnowledge;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentDeploymentSource;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingDigest;
import io.github.ohyusu.longo.durable.evidence.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.*;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.ReadDisclosureBinding;
import com.alibaba.compileflow.durable.api.effect.EffectExecutionStatus;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.sql.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * Adopts verified observations under the existing Session lock. No dispatch, retry or cancellation authority.
 * Coverage remains PARTIAL: this projection does not claim a complete inventory of external work.
 */
final class PostgresSessionEffects {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final int MAX_SOURCES = 4096;
    private static final String SOURCE_SCHEMA = "cfa.effect-source-observation/1";
    private final String domain;
    private final SessionContractSettings settings;
    private final DurableAgentDeploymentSource deployments;
    private final PostgresReadDisclosures readDisclosures;
    private final ReadSource readSource;
    private final ReadSource suppliedReadSource;

    PostgresSessionEffects(String domain, SessionContractSettings settings, DurableAgentDeploymentSource deployments) {
        this(domain, settings, deployments, null);
    }

    PostgresSessionEffects(String domain, SessionContractSettings settings, DurableAgentDeploymentSource deployments,
            ReadSource readSource) {
        this(domain, settings, deployments, readSource, null);
    }

    private PostgresSessionEffects(String domain, SessionContractSettings settings,
            DurableAgentDeploymentSource deployments, ReadSource readSource,
            PostgresReadDisclosures.SessionClosure closure) {
        this.domain = Objects.requireNonNull(domain);
        this.settings = Objects.requireNonNull(settings);
        this.deployments = Objects.requireNonNull(deployments);
        this.readDisclosures = new PostgresReadDisclosures(domain, settings, deployments, closure);
        this.suppliedReadSource = readSource;
        this.readSource = readSource == null ? readDisclosures::read : readSource;
    }

    /** Request-local view; never assign it back to the long-lived authority. */
    PostgresSessionEffects forRead(Connection c, SessionRef session) {
        return new PostgresSessionEffects(domain, settings, deployments, suppliedReadSource,
                readDisclosures.sessionClosure(c, session));
    }

    /**
     * Caller already holds the Session head lock. Returns the new head revision.
     */
    long refresh(Connection c, TurnRef turn, String exactRunId, long lockedHeadRevision) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT h.revision,h.command_scope_ref,t.run_id FROM cfa_durable_session_head h "
                + "JOIN cfa_durable_submission t USING(scope_id,session_id) WHERE h.scope_id=? AND h.session_id=? AND t.turn_id=?")) {
            bind(s, domain, turn.sessionRef().sessionId(), turn.turnId());
            try (var r = s.executeQuery()) {
                if (!r.next() || r.getLong(1) != lockedHeadRevision || !turn
                    .sessionRef()
                    .scope()
                    .equals(r.getString(2)) || !exactRunId.equals(r.getString(3))) {
                    throw failure();
                }
            }
        }
        Scan scan = new Scan(c, turn, exactRunId);
        scan.receipts();
        scan.nativeTools();
        long revision = lockedHeadRevision;
        for (Candidate candidate : scan.operations.values()) {
            Optional<Observation> previous = latest(c, turn, candidate.operationId, Long.MAX_VALUE);
            if (previous.isPresent()) {
                Observation old = previous.orElseThrow();
                if (old.effectKind() != candidate.kind) {
                    throw failure();
                }
                // Proposals do not claim the business identity. Only incompatible permanent receipts are corrupt.
                requireCompatibleClaims(c, old, candidate.observation(revision + 1));
                boolean supplementRead = old.effectKind() == EffectKind.READ && candidate.readDisclosureRef != null
                        && readDisclosures.reference(c, old.sourceRefs()).isEmpty();
                if (supplementRead) {
                    // New provenance is adopted at a new revision; the old cut remains without a disclosure grant.
                    candidate = Candidate.from(old, null).withReadRef(candidate.readDisclosureRef, PostgresSessionAuthority.now(c));
                }
                // Never erase permanent target knowledge, or uncertainty from an earlier dispatch.
                // Equal/weaker UNKNOWN facts from another proposal do not replace the chosen source on each scan.
                // The same proposal may still progress from IN_FLIGHT to MAY_HAVE_DISPATCHED or ACKNOWLEDGED.
                if (!supplementRead && (old.basis() == EffectEvidence.Basis.TARGET_RECEIPT
                        || old.effectKnowledge() == EffectKnowledge.APPLIED
                        || candidate.knowledge == EffectKnowledge.UNKNOWN
                        && old.effectKnowledge() == EffectKnowledge.NOT_APPLIED
                        || candidate.knowledge == EffectKnowledge.UNKNOWN
                        && candidate.dispatch == DispatchKnowledge.NOT_DISPATCHED
                        && old.dispatchKnowledge() != DispatchKnowledge.NOT_DISPATCHED
                        || old.effectKind() == EffectKind.WRITE && old.effectKnowledge() == EffectKnowledge.UNKNOWN
                        && candidate.knowledge == EffectKnowledge.UNKNOWN
                        && !old.canonicalPreparedRef().equals(Optional.ofNullable(candidate.prepared).map(PreparedOperation::digest))
                        && dispatchRank(old.dispatchKnowledge()) >= dispatchRank(candidate.dispatch))) {
                    candidate = Candidate.from(old,
                            old.preparedRef().isPresent() ? loadPrepared(c, old.preparedRef().orElseThrow()) : null);
                }
            }
            PreparedOperation relationshipPrepared = scan.operations.get(candidate.operationId).proposal;
            boolean linked = linked(c, turn, candidate.operationId);
            Observation next = candidate.observation(revision + 1);
            boolean changed = previous.isEmpty() || !sameFact(previous.orElseThrow(), next);
            if (!changed && linked) {
                continue;
            }
            revision = Math.addExact(revision, 1);
            if (changed) {
                next = candidate.observation(revision);
                insert(c, turn, next);
            }
            if (!linked) {
                try (var s = c.prepareStatement(
                        "INSERT INTO cfa_durable_session_turn_effect(scope_id,session_id,turn_id,operation_id,"
                        + "linked_revision,prepared_ref) VALUES(?,?,?,?,?,?)")) {
                    bind(s, domain, turn.sessionRef().sessionId(), turn.turnId(), candidate.operationId, revision,
                            relationshipPrepared == null ? null : relationshipPrepared.digest().substring(7));
                    s.executeUpdate();
                }
            }
            byte[] event = canonical(Map.of("turnRef", turnMap(turn), "operationRef",
                    Map.of("scope", turn.sessionRef().scope(), "operationId", candidate.operationId), "effectRevision",
                    Long.toString(changed ? revision : previous.orElseThrow().revision())));
            try (var s = c.prepareStatement(
                    "INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_"
                    + "bytes,fact_digest) VALUES(?,?,?,'EFFECT_OBSERVED',?,?)")) {
                bind(s, domain, turn.sessionRef().sessionId(), revision, event, sha(event));
                s.executeUpdate();
            }
        }
        if (revision != lockedHeadRevision) {
            try (var s = c.prepareStatement(
                    "UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=? AND revision=?")) {
                bind(s, revision, domain, turn.sessionRef().sessionId(), lockedHeadRevision);
                if (s.executeUpdate() != 1) {
                    throw failure();
                }
            }
        }
        return revision;
    }

    List<Observation> atCut(Connection c, TurnRef turn, long revision) throws SQLException {
        return projectAtCut(c, turn, revision, (observation, source) -> observation);
    }

    /**
     * Validates every retained source before returning. The projection must only check current disclosure
     * permission; it grants no execution authority. Do not retain the full source beyond its projection.
     */
    <T> List<T> projectAtCut(Connection c, TurnRef turn, long revision, ObservationProjection<T> projection)
            throws SQLException {
        List<T> values = new ArrayList<>();
        try (var s = c.prepareStatement(
                "SELECT DISTINCT ON (e.operation_id) e.*,t.prepared_ref AS relationship_prepared_ref FROM cfa_durable_session_turn_effect t "
                + "JOIN cfa_durable_session_effect_revision e USING(scope_id,session_id,operation_id) "
                + "WHERE t.scope_id=? AND t.session_id=? AND t.turn_id=? AND t.linked_revision<=? AND e.revision<=? "
                + "ORDER BY e.operation_id,e.revision DESC LIMIT ?")) {
            bind(s, domain, turn.sessionRef().sessionId(), turn.turnId(), revision, revision, MAX_SOURCES + 1);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    if (values.size() == MAX_SOURCES) {
                        throw failure();
                    }
                    Observation raw = read(r);
                    Optional<ReadDisclosureBinding> disclosure = Optional.empty();
                    if (raw.effectKind() == EffectKind.READ) {
                        disclosure = readDisclosure(c, turn, raw);
                        if (disclosure.isPresent() && !disclosure.orElseThrow().turnRef().equals(turn)) throw failure();
                    }
                    String p = r.getString("relationship_prepared_ref");
                    values.add(
                            projection.apply(new Observation(raw.operationId(), raw.revision(), raw.effectKind(), raw.effectKnowledge(),
                                    raw.dispatchKnowledge(), raw.basis(), raw.sourceRefs(), raw.observedAt(),
                                    Optional.ofNullable(p).map(v -> "sha256:" + v), raw.canonicalPreparedRef()), disclosure));
                }
            }
        }
        return List.copyOf(values);
    }

    private Optional<ReadDisclosureBinding> readDisclosure(Connection c, TurnRef turn, Observation observation)
            throws SQLException {
        ReadEvidenceCache cache = readDisclosures.readCache(c, turn.sessionRef());
        ReadProofKey key = new ReadProofKey(domain, turn, observation);
        ReadDisclosureBinding known = cache == null ? null : (ReadDisclosureBinding) cache.get(key);
        if (known != null) {
            readDisclosures.verifyCachedSource(c, turn);
            if (!known.turnRef().equals(turn)) throw failure();
            return Optional.of(known);
        }
        Optional<ReadDisclosureBinding> loaded = readSource.read(c, observation.operationId(), observation.sourceRefs());
        if (loaded.isEmpty()) return loaded;
        ReadDisclosureBinding binding = loaded.orElseThrow();
        if (!binding.turnRef().equals(turn)) throw failure();
        if (cache != null && readDisclosures.retainablePublication(c, turn, binding.release())) {
            long chars = observation.operationId().length() + turn.toString().length();
            for (String ref : observation.sourceRefs()) chars = Math.addExact(chars, ref.length());
            chars += binding.toolBindingId().length() + binding.resourceSlot().length()
                    + binding.resourceContractRef().length() + binding.credentialSlot().length();
            // Publication and Retained binding are pinned once by the owner; proofs hold only bounded fields.
            cache.remember(key, binding, Math.addExact(8192L, Math.multiplyExact(chars, 8L)));
        }
        return loaded;
    }

    private record ReadProofKey(String domain, TurnRef turn, Observation observation) {}

    @FunctionalInterface
    interface ObservationProjection<T> {
        T apply(Observation observation, Optional<ReadDisclosureBinding> readDisclosure) throws SQLException;
    }

    @FunctionalInterface
    interface ReadSource {
        Optional<ReadDisclosureBinding> read(Connection connection, String operationId, List<String> sourceRefs)
                throws SQLException;
    }

    Optional<PreparedOperation> prepared(Connection c, Observation value) throws SQLException {
        return prepared(c, value, value.preparedRef());
    }

    Optional<PreparedOperation> canonicalPrepared(Connection c, Observation value) throws SQLException {
        return prepared(c, value, value.canonicalPreparedRef());
    }

    private Optional<PreparedOperation> prepared(Connection c, Observation value, Optional<String> ref) throws SQLException {
        if (ref.isEmpty()) return Optional.empty();
        PreparedOperation p = loadPrepared(c, ref.orElseThrow());
        if (!writeId(p).equals(value.operationId()) || value.effectKind() != EffectKind.WRITE) throw failure();
        if (!(p instanceof PreparedCall)) {
            verifyPreparedOperation(c, p);
            if (p instanceof PreparedBusinessOperation business && value.basis() == EffectEvidence.Basis.TARGET_RECEIPT) {
                String receiptRef = targetReceiptRef(c, value);
                BusinessReceipt receipt = BusinessReceipt.read(load(c, receiptRef, BusinessReceipt.SCHEMA), receiptRef);
                MaterialJoins.businessReceipt(business, receipt);
                if (value.effectKnowledge() != businessKnowledge(receipt)
                        || value.dispatchKnowledge() != DispatchKnowledge.ACKNOWLEDGED) throw failure();
            } else if (value.effectKnowledge() != EffectKnowledge.UNKNOWN
                    || value.basis() == EffectEvidence.Basis.TARGET_RECEIPT) throw failure();
        }
        return Optional.of(p);
    }

    record Observation(String operationId, long revision, EffectKind effectKind, EffectKnowledge effectKnowledge,
            DispatchKnowledge dispatchKnowledge, EffectEvidence.Basis basis, List<String> sourceRefs, Instant observedAt,
            Optional<String> preparedRef, Optional<String> canonicalPreparedRef) {
        Observation(String operationId, long revision, EffectKind effectKind, EffectKnowledge effectKnowledge,
                DispatchKnowledge dispatchKnowledge, EffectEvidence.Basis basis, List<String> sourceRefs,
                Instant observedAt, Optional<String> preparedRef) {
            this(operationId, revision, effectKind, effectKnowledge, dispatchKnowledge, basis, sourceRefs,
                    observedAt, preparedRef, preparedRef);
        }
        Observation {
            sourceRefs = List.copyOf(sourceRefs);
            Objects.requireNonNull(preparedRef);
            Objects.requireNonNull(canonicalPreparedRef);
        }
        EffectEvidence evidence(String scope) {
            return EffectEvidence.of(OperationRef.of(scope, operationId), effectKind, effectKnowledge, dispatchKnowledge,
                    basis, sourceRefs, observedAt);
        }
    }

    static DispatchKnowledge nativeDispatch(PostgresDurableStore.EffectObservation observed) {
        boolean started = false;
        for (var attempt : observed.attempts()) {
            if (attempt.operation() == DurableStore.EffectOperation.DISPATCH && attempt.startedAt() != null) {
                started = true;
                if (observed.status() == EffectExecutionStatus.RUNNING
                        && observed.runningOperation() == DurableStore.EffectOperation.DISPATCH
                        && attempt.token().equals(observed.currentAttemptToken())
                        && attempt.recordedAt() == null && attempt.notExecutedAt() == null) {
                    return DispatchKnowledge.IN_FLIGHT;
                }
            }
        }
        return started || observed.unknownSince() != null
                ? DispatchKnowledge.MAY_HAVE_DISPATCHED : DispatchKnowledge.NOT_DISPATCHED;
    }

    /** Resolves only the retained original target receipt referenced by the authoritative CF Tool result. */
    Candidate businessTarget(Connection c, Candidate requested, ToolResult result, String source, Instant at)
            throws SQLException {
        if (!(requested.prepared instanceof PreparedBusinessOperation original)) throw failure();
        String ref = result.metadata().get(BusinessReceipt.REFERENCE_METADATA_KEY);
        if (ref == null) return requested; // A successful handler without target evidence remains UNKNOWN.
        BusinessReceipt receipt = BusinessReceipt.read(load(c, ref, BusinessReceipt.SCHEMA), ref);
        MaterialJoins.businessReceipt(original, receipt);
        BusinessReceiptResults.verifyObservation(receipt, result);
        return requested.known(businessKnowledge(receipt), DispatchKnowledge.ACKNOWLEDGED,
                EffectEvidence.Basis.TARGET_RECEIPT, List.of(ref, "sha256:" + source), at);
    }

    private static EffectKnowledge businessKnowledge(BusinessReceipt receipt) {
        return switch (receipt.knowledge()) {
            case APPLIED -> EffectKnowledge.APPLIED;
            case NOT_APPLIED -> EffectKnowledge.NOT_APPLIED;
            case UNKNOWN -> EffectKnowledge.UNKNOWN;
        };
    }

    private final class Scan {
        final Connection c;
        final TurnRef turn;
        final String run;
        final EvidenceDocuments documents;
        final PostgresReadDisclosures.SourceSession sourceSession;
        final Map<String, Candidate> operations = new TreeMap<>();
        final Map<String, Materialized> materialized = new HashMap<>();
        final Set<String> confirmedToolEffects = new HashSet<>();
        final Set<String> verifiedPrepared = new HashSet<>();
        long bytesRead;

        Scan(Connection c, TurnRef turn, String run) {
            this.c = c;
            this.turn = turn;
            this.run = run;
            sourceSession = readDisclosures.sourceSession(c, turn);
            documents = new EvidenceDocuments(new DurableEvidenceStore() {
                public byte[] get(String bare) {
                    try {
                        byte[] bytes =
                                sourceSession.material(c, turn, settings, "sha256:" + bare,
                                        "cfa.runtime-evidence-block/1");
                        bytesRead = Math.addExact(bytesRead, bytes.length);
                        if (bytesRead > 64L * 1024 * 1024) {
                            throw failure();
                        }
                        return bytes;
                    } catch (SQLException e) {
                        throw new IllegalStateException("Original effect evidence unavailable", e);
                    }
                }

                public void put(String digest, byte[] bytes) {
                    throw failure();
                }

                public Optional<String> receipt(String r, String e, String o, String d) {
                    throw failure();
                }

                public void confirm(String r, String e, String o, String q, String d) {
                    throw failure();
                }
            }, sourceSession.readCache(c, turn));
        }

        void receipts() throws SQLException {
            List<Receipt> receipts = new ArrayList<>();
            try (var s = c.prepareStatement(
                    "SELECT effect_id,operation,request_digest,result_digest FROM cfa_durable_receipt "
                    + "WHERE tenant=? AND run_id=? AND operation IN('materialize','admission','approval','tool') ORDER BY effect_id,operation LIMIT ?")) {
                bind(s, settings.storageNamespaceRef(), run, MAX_SOURCES + 1);
                try (var r = s.executeQuery()) {
                    while (r.next()) {
                        if (receipts.size() == MAX_SOURCES) {
                            throw failure();
                        }
                        receipts.add(new Receipt(r.getString(1), r.getString(2), r.getString(3), r.getString(4)));
                    }
                }
            }
            for (Receipt receipt : receipts) {
                if (receipt.operation.equals("materialize")) {
                    var observed = documents.read(receipt.result, DurableAgentProcessActions.Observation.class);
                    frame(observed.frame());
                    if (observed.frame().currentStep().isEmpty()) {
                        continue;
                    }
                    DurableStepEvidence step = DurableStepEvidence.decode(observed.frame().currentStep());
                    Materialized value =
                            new Materialized(receipt.effect, receipt.result, observed.frame().bindingDigest(), step);
                    if (materialized.put(step.providerTurn() + ":" + step.stepDigest(), value) != null) {
                        throw failure();
                    }
                }
            }
            for (Receipt receipt : receipts) {
                if (receipt.operation.equals("materialize")) {
                    continue;
                }
                DurableAgentFrame input = documents.read(receipt.request, DurableAgentFrame.class);
                frame(input);
                if (input.currentStep().isEmpty()) {
                    continue;
                }
                if (receipt.operation.equals("approval")) {
                    var approval = documents.read(receipt.result, DurableAgentProcessActions.ApprovalObservation.class);
                    if (!receipt.request.equals(approval.waitObservation().requestId()) || input.toolBatchAdmitted()
                            || input.toolApprovalRequest().isEmpty()) {
                        throw failure();
                    }
                    boolean precluded = approval.decision().outcome() != DurableToolApprovalDecision.Outcome.APPROVED;
                    batch(input, input, receipt.request, receipt.result, approval.waitObservation().observedAt(), precluded);
                } else {
                    var observed = documents.read(receipt.result, DurableAgentProcessActions.Observation.class);
                    frame(observed.frame());
                    if (!input.bindingDigest().equals(observed.frame().bindingDigest())) {
                        throw failure();
                    }
                    if (receipt.operation.equals("admission")) {
                        boolean precluded = !input.toolBatchAdmitted() && input.toolIndex() == 0
                                && input.stagedToolMessages().isEmpty() && observed.frame().outcome().terminal();
                        batch(input, observed.frame(), receipt.request, receipt.result, observed.observedAt(), precluded);
                    } else {
                        tool(input, observed.frame(), receipt.request, receipt.result, observed.observedAt());
                        confirmedToolEffects.add(receipt.effect);
                    }
                }
            }
        }

        void batch(DurableAgentFrame input, DurableAgentFrame observed, String frameRef, String source, Instant at, boolean precluded)
                throws SQLException {
            var state =
                    DurableAgentStateCodec.decode(input.agentState(),
                            AgentRunLimitsCodec.decode(input.runLimits()));
            if (state.phase() != AgentLoopState.Phase.TOOLS_PENDING
                    || state.messages().isEmpty()) {
                return;
            }
            for (ToolCall call : state.messages().get(state.messages().size() - 1).toolCalls()) {
                Candidate value = identify(input, observed, call, frameRef, source, at);
                if (value == null) {
                    continue;
                }
                if (precluded && value.kind == EffectKind.READ) {
                    value = value.known(EffectKnowledge.NOT_APPLIED, DispatchKnowledge.NOT_DISPATCHED,
                            EffectEvidence.Basis.PRE_DISPATCH_DECISION, List.of("sha256:" + source), at);
                }
                merge(value);
            }
        }

        void tool(DurableAgentFrame input, DurableAgentFrame observed, String frameRef, String source, Instant at) throws SQLException {
            if (input.currentToolCall().isEmpty()) {
                throw failure();
            }
            ToolCall call = AgentObservationCodec.decodeToolCall(input.currentToolCall());
            Candidate value = identify(input, input, call, frameRef, source, at);
            if (value == null) {
                return;
            }
            if (observed.currentToolResult().isEmpty()) {
                // executeTool's exact deadline guard runs before constructing/invoking the Tool executor.
                if (value.kind == EffectKind.READ && observed.outcome().terminal() && input.deadlineExpired(at)) {
                    value = value.known(EffectKnowledge.NOT_APPLIED, DispatchKnowledge.NOT_DISPATCHED,
                            EffectEvidence.Basis.PRE_DISPATCH_DECISION, List.of("sha256:" + source), at);
                }
                merge(value);
                return;
            }
            if (!input.currentToolCall().equals(observed.currentToolCall())) {
                throw failure();
            }
            ToolResult result = AgentObservationCodec.decodeToolResult(observed.currentToolResult());
            value = value.acknowledged(result, source, at);
            if (value.prepared instanceof PreparedBusinessOperation) {
                value = businessTarget(c, value, result, source, at);
            } else if (result.outcome() == ToolResult.Outcome.SUCCEEDED && value.prepared instanceof PreparedCall) {
                value = target(value, result, source, at);
            }
            merge(value);
        }

        Candidate target(Candidate requested, ToolResult result, String source, Instant at) throws SQLException {
            if (!(requested.prepared instanceof PreparedCall requestedPg)) throw failure();
            Map<?, ?> payload =
                    JSON.readValue(result.structuredJson().orElseThrow(PostgresSessionEffects::failure), Map.class);
            if (!(payload.get("receiptRef") instanceof String ref)
                    || !(payload.get("resultRef") instanceof String resultRef)) {
                throw failure();
            }
            TargetReceipt receipt = TargetReceipt.read(load(c, ref, TargetReceipt.SCHEMA), ref);
            if (!receipt.resultRef().equals(resultRef)) {
                throw failure();
            }
            RefundResult refund = RefundResult.read(load(c, resultRef, RefundResult.SCHEMA), resultRef);
            DispatchEvidence dispatch = DispatchEvidence.read(load(c, receipt.dispatchEvidenceRef(),
                            DispatchEvidence.SCHEMA), receipt.dispatchEvidenceRef());
            PreparedOperation loaded = loadPrepared(c, receipt.preparedCallRef());
            if (!(loaded instanceof PreparedCall original)) throw failure();
            ApprovalFact approval =
                    ApprovalFact.read(load(c, receipt.approvalFactRef(), ApprovalFact.SCHEMA), receipt.approvalFactRef());
            MaterialJoins.originalReceipt(requestedPg.operation(), requestedPg.resource(), receipt);
            MaterialJoins.receipt(receipt, refund, dispatch, original, approval);
            return requested.known(EffectKnowledge.APPLIED, DispatchKnowledge.ACKNOWLEDGED,
                    EffectEvidence.Basis.TARGET_RECEIPT,
                    List.of(ref, resultRef, receipt.dispatchEvidenceRef(), "sha256:" + source), at).canonical(original);
        }

        Candidate identify(DurableAgentFrame input, DurableAgentFrame withPrepared, ToolCall call, String frameRef, String source,
                Instant at) throws SQLException {
            DurableStepEvidence compact = DurableStepEvidence.decode(input.currentStep());
            Materialized original = materialized.get(compact.providerTurn() + ":" + compact.stepDigest());
            if (original == null || !original.binding.equals(input.bindingDigest())
                    || !original.step.compactAfterProvider().equals(compact)) {
                throw failure();
            }
            var deployment = deployments.resolve(new DurableAgentBindingDigest(input.bindingDigest()));
            if (deployment.isEmpty()) {
                // Uncovered historical classification cannot authorize disclosure of derived model/tool output.
                throw new SessionAuthorityException(
                        SessionAuthorityException.Reason.RELEASE_UNAVAILABLE);
            }
            var visible = original.step.findTool(call.toolName());
            if (visible.isEmpty()) {
                return null;
            }
            var binding = visible.orElseThrow().resolve(deployment.orElseThrow());
            var kind = binding.tool().tool().effectKind();
            if (kind == io.github.ohyusu.longo.api.tool.EffectKind.READ_ONLY) {
                String identity = PostgresReadDisclosures.readOperationId(run, compact, call);
                var sourceInput = readDisclosures.source(c, turn, input, "sha256:" + frameRef, original.effect,
                        "sha256:" + original.observation, original.step, binding, call, sourceSession);
                var disclosure = Objects.requireNonNull(settings.effectDisclosure().bindRead(sourceInput));
                Candidate candidate = new Candidate(identity, EffectKind.READ, EffectKnowledge.UNKNOWN,
                        DispatchKnowledge.NOT_DISPATCHED, EffectEvidence.Basis.NATIVE_DISPATCH,
                        List.of("sha256:" + source), micro(at), null);
                return disclosure.isEmpty() ? candidate : candidate.withReadRef(
                        readDisclosures.retain(c, identity, sourceInput, disclosure.orElseThrow()), at);
            }
            if (kind != io.github.ohyusu.longo.api.tool.EffectKind.WRITE) {
                return null;
            }
            Optional<String> ref = withPrepared.preparedCall(call.id().value());
            if (ref.isEmpty()) {
                ref = input.preparedCall(call.id().value());
            }
            // Model input never supplies trusted business identity.
            if (ref.isEmpty()) {
                return null;
            }
            PreparedOperation p = loadPrepared(c, ref.orElseThrow());
            PreparedCallSource.verify(p, call);
            verifyPreparation(p);
            if (!p.source().turnRef().equals(turn) || !p.source().occurrenceRef().runRef().runId().equals(run)) {
                throw failure();
            }
            StepMaterial step =
                    StepMaterial.read(load(c, p.source().stepMaterialRef(), StepMaterial.SCHEMA), p.source().stepMaterialRef());
            if (!step.turnRef().equals(turn) || !step.stepRef().runRef().equals(p.source().occurrenceRef().runRef())
                    || !step.stepRef().stepId().equals(original.effect)
                    || !step.visibleToolBindingIds().contains(p.source().toolBindingId())
                    || !step.releaseRef().equals(p.source().releaseRef())
                    || !step.sessionBindingRef().equals(p.source().sessionBindingRef())) {
                throw failure();
            }
            if (!(p instanceof PreparedCall)) verifyPreparedOperation(c, p);
            return new Candidate(writeId(p), EffectKind.WRITE, EffectKnowledge.UNKNOWN, DispatchKnowledge.NOT_DISPATCHED,
                    EffectEvidence.Basis.NATIVE_DISPATCH, List.of("sha256:" + source, p.digest()), micro(at), p);
        }

        void verifyPreparation(PreparedOperation p) throws SQLException {
            if (verifiedPrepared.contains(p.digest())) {
                return;
            }
            try (var s = c.prepareStatement(
                    "SELECT result_digest FROM cfa_durable_receipt WHERE tenant=? AND run_id=? AND effect_id=? AND operation='admission'")) {
                bind(s, settings.storageNamespaceRef(), run, p.source().occurrenceRef().effectId());
                try (var r = s.executeQuery()) {
                    if (!r.next()) {
                        throw failure();
                    }
                    var observed = documents.read(r.getString(1), DurableAgentProcessActions.Observation.class);
                    frame(observed.frame());
                    if (!observed.frame().preparedCall(p.source().sourceToolCallId()).orElse("").equals(p.digest())) {
                        throw failure();
                    }
                }
            }
            verifiedPrepared.add(p.digest());
        }

        void nativeTools() throws SQLException {
            Set<UUID> confirmed = confirmedToolEffects.stream().map(UUID::fromString)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            for (var observed : PostgresDurableStore.observeEffects(c, new ProcessRunId(run), "tool", confirmed,
                    MAX_SOURCES, 65_536)) {
                byte[] inputBytes = observed.input().bytes();
                bytesRead = Math.addExact(bytesRead, inputBytes.length);
                if (bytesRead > 64L * 1024 * 1024 || observed.attempts().size() > MAX_SOURCES) {
                    throw failure();
                }
                Map<?, ?> encoded = JSON.readValue(observed.input().payload(), Map.class);
                DurableAgentContinuation continuation =
                        JSON.convertValue(encoded.get("input"), DurableAgentContinuation.class);
                if (continuation == null || !continuation.runId().equals(run)
                        || !continuation.route().equals("TOOL")) {
                    throw failure();
                }
                DurableAgentFrame input = documents.read(continuation.frameRef(), DurableAgentFrame.class);
                frame(input);
                ToolCall call = AgentObservationCodec.decodeToolCall(input.currentToolCall());
                String effect = observed.effectId().toString();
                String inputDigest = sha(inputBytes);
                List<Map<String, Object>> attempts = new ArrayList<>();
                for (var attempt : observed.attempts()) {
                    if (!inputDigest.equals(attempt.inputDigest())) {
                        throw failure();
                    }
                    Map<String, Object> row = new TreeMap<>();
                    row.put("attempt_token", attempt.token().toString());
                    row.put("operation", attempt.operation().name());
                    row.put("input_digest", attempt.inputDigest());
                    row.put("started_at", timestampText(attempt.startedAt()));
                    row.put("not_executed_at", timestampText(attempt.notExecutedAt()));
                    row.put("recorded_at", timestampText(attempt.recordedAt()));
                    row.put("result_receipt", Objects.toString(attempt.receipt(), ""));
                    attempts.add(row);
                }
                Instant at = PostgresSessionAuthority.now(c);
                // Retain the exact single-snapshot native provenance before referencing it.
                byte[] source = canonical(Map.of("schema", SOURCE_SCHEMA, "run", run, "effect", effect,
                        "inputEnvelopeDigest", "sha256:" + inputDigest, "inputFrameRef",
                        "sha256:" + continuation.frameRef(), "status", observed.status().name(), "runningOperation",
                        Objects.toString(observed.runningOperation(), ""), "unknownSince",
                        timestampText(observed.unknownSince()), "currentAttemptToken",
                        Objects.toString(observed.currentAttemptToken(), ""), "attempts", attempts));
                String sourceRef = PostgresSessionMaterials.retain(c, settings, turn.sessionRef().scope(),
                        "TURN", turn.turnId(), SOURCE_SCHEMA, source);
                Candidate value = identify(input, input, call, continuation.frameRef(), sourceRef.substring(7), at);
                if (value != null) {
                    merge(value.known(EffectKnowledge.UNKNOWN, nativeDispatch(observed),
                            EffectEvidence.Basis.NATIVE_DISPATCH, List.of(sourceRef), at));
                }
            }
        }
        void frame(DurableAgentFrame value) {
            if (!value.agentRunId().equals(run)) {
                throw failure();
            }
        }

        void merge(Candidate value) throws SQLException {
            Candidate old = operations.get(value.operationId);
            if (old != null) {
                if (old.kind != value.kind) throw failure();
                requireCompatibleClaims(c, old.observation(1), value.observation(1));
                if (rank(old) > rank(value) || rank(old) == rank(value) && old.at.compareTo(value.at) >= 0) return;
            }
            operations.put(value.operationId, value);
        }
    }

    private record Materialized(String effect, String observation, String binding, DurableStepEvidence step) {}
    private record Receipt(String effect, String operation, String request, String result) {}

    record Candidate(String operationId, EffectKind kind, EffectKnowledge knowledge, DispatchKnowledge dispatch,
            EffectEvidence.Basis basis, List<String> sources, Instant at, PreparedOperation prepared, PreparedOperation proposal,
            String readDisclosureRef) {
        Candidate(String operationId, EffectKind kind, EffectKnowledge knowledge, DispatchKnowledge dispatch,
                EffectEvidence.Basis basis, List<String> sources, Instant at, PreparedOperation prepared) {
            this(operationId, kind, knowledge, dispatch, basis, sources, at, prepared, prepared, null);
        }
        Candidate known(EffectKnowledge k, DispatchKnowledge d, EffectEvidence.Basis b, List<String> s, Instant t) {
            return new Candidate(operationId, kind, k, d, b, readSources(s, readDisclosureRef), micro(t), prepared, proposal, readDisclosureRef);
        }
        Candidate acknowledged(ToolResult result, String source, Instant observedAt) {
            // A native acknowledgement is not an original file journal or a permanent PG receipt.
            boolean readApplied = kind == EffectKind.READ && result.outcome() == ToolResult.Outcome.SUCCEEDED;
            return known(readApplied ? EffectKnowledge.APPLIED : EffectKnowledge.UNKNOWN,
                    DispatchKnowledge.ACKNOWLEDGED, readApplied ? EffectEvidence.Basis.READ_RESULT : EffectEvidence.Basis.NATIVE_DISPATCH,
                    List.of("sha256:" + source), observedAt);
        }
        Candidate canonical(PreparedOperation originalClaim) {
            return new Candidate(operationId, kind, knowledge, dispatch, basis, sources, at, originalClaim, proposal, readDisclosureRef);
        }
        Candidate withReadRef(String ref, Instant observedAt) {
            if (kind != EffectKind.READ) throw failure();
            return new Candidate(operationId, kind, knowledge, dispatch, basis, readSources(sources, ref), micro(observedAt), prepared, proposal, ref);
        }
        Observation observation(long revision) {
            return new Observation(operationId, revision, kind, knowledge, dispatch, basis,
                    sources.stream().distinct().sorted().toList(), at,
                    Optional.ofNullable(prepared).map(PreparedOperation::digest));
        }
        static Candidate from(Observation o, PreparedOperation p) {
            return new Candidate(o.operationId(), o.effectKind(), o.effectKnowledge(), o.dispatchKnowledge(), o.basis(),
                    o.sourceRefs(), o.observedAt(), p);
        }
        private static List<String> readSources(List<String> sources, String ref) {
            if (ref == null) return sources;
            TreeSet<String> result = new TreeSet<>(sources); result.add(ref); return List.copyOf(result);
        }
    }

    void requireCompatibleClaims(Connection c, Observation left, Observation right) throws SQLException {
        if (left.effectKind() != EffectKind.WRITE) return;
        if (right.effectKind() != EffectKind.WRITE) throw failure();
        // Known opposite conclusions are symmetric conflicts, never ranked upgrades.
        if (left.effectKnowledge() != EffectKnowledge.UNKNOWN && right.effectKnowledge() != EffectKnowledge.UNKNOWN
                && left.effectKnowledge() != right.effectKnowledge()) throw failure();
        // Even an explicitly UNKNOWN permanent target receipt is immutable. Absence has no receipt at all.
        if (left.basis() == EffectEvidence.Basis.TARGET_RECEIPT
                && right.basis() == EffectEvidence.Basis.TARGET_RECEIPT
                && !targetReceiptRef(c, left).equals(targetReceiptRef(c, right))) throw failure();
    }

    private String targetReceiptRef(Connection c, Observation observation) throws SQLException {
        if (observation.basis() != EffectEvidence.Basis.TARGET_RECEIPT) throw failure();
        // Strong material namespaces retain the authenticated plaintext schema. The original receipt is never inferred
        // from a proposal's parameters or selected by source-ref ordering.
        String[] digests = observation.sourceRefs().stream().map(ref -> ref.substring(7)).toArray(String[]::new);
        try (var s = c.prepareStatement("SELECT digest,plaintext_schema FROM cfa_durable_content WHERE tenant=? "
                + "AND plaintext_schema IN (?,?) AND digest::text=ANY(?)")) {
            bind(s, settings.storageNamespaceRef(), TargetReceipt.SCHEMA, BusinessReceipt.SCHEMA, c.createArrayOf("text", digests));
            try (var rows = s.executeQuery()) {
                if (!rows.next()) throw failure();
                String ref = "sha256:" + rows.getString(1);
                String schema = rows.getString(2);
                if (rows.next()) throw failure();
                if (TargetReceipt.SCHEMA.equals(schema)) TargetReceipt.read(load(c, ref, schema), ref);
                else if (BusinessReceipt.SCHEMA.equals(schema)) BusinessReceipt.read(load(c, ref, schema), ref);
                else throw failure();
                return ref;
            }
        }
    }

    private static int rank(Candidate c) {
        if (c.knowledge == EffectKnowledge.APPLIED) {
            return 10;
        }
        if (c.knowledge == EffectKnowledge.NOT_APPLIED) {
            return 9;
        }
        return c.basis == EffectEvidence.Basis.TARGET_RECEIPT ? 5 : dispatchRank(c.dispatch);
    }

    private static int dispatchRank(DispatchKnowledge knowledge) {
        return switch (knowledge) {
            case ACKNOWLEDGED -> 2;
            case IN_FLIGHT -> 4;
            case MAY_HAVE_DISPATCHED -> 3;
            case NOT_DISPATCHED -> 1;
        };
    }

    private Optional<Observation> latest(Connection c, TurnRef turn, String id, long cut) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT * FROM cfa_durable_session_effect_revision WHERE scope_id=? AND session_id=? AND "
                + "operation_id=? AND revision<=? ORDER BY revision DESC LIMIT 1")) {
            bind(s, domain, turn.sessionRef().sessionId(), id, cut);
            try (var r = s.executeQuery()) {
                return r.next() ? Optional.of(read(r)) : Optional.empty();
            }
        }
    }

    private boolean linked(Connection c, TurnRef turn, String id) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT 1 FROM cfa_durable_session_turn_effect WHERE scope_id=? AND session_id=? AND turn_id=? AND operation_id=?")) {
            bind(s, domain, turn.sessionRef().sessionId(), turn.turnId(), id);
            try (var r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    private void insert(Connection c, TurnRef turn, Observation o) throws SQLException {
        try (var s = c.prepareStatement(
                "INSERT INTO cfa_durable_session_effect_revision(scope_id,session_id,operation_id,revision,"
                + "effect_kind,effect_knowledge,dispatch_knowledge,basis,source_refs,observed_at,prepared_"
                + "ref,fact_digest) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")) {
            bind(s, domain, turn.sessionRef().sessionId(), o.operationId(), o.revision(), o.effectKind().name(),
                    o.effectKnowledge().name(), o.dispatchKnowledge().name(), o.basis().name(),
                    c.createArrayOf("text", o.sourceRefs().toArray(String[]::new)), Timestamp.from(o.observedAt()),
                    o.preparedRef().map(v -> v.substring(7)).orElse(null), factDigest(o));
            s.executeUpdate();
        }
    }

    private static Observation read(ResultSet r) throws SQLException {
        String p = r.getString("prepared_ref");
        Observation o = new Observation(r.getString("operation_id"), r.getLong("revision"),
                EffectKind.valueOf(r.getString("effect_kind")), EffectKnowledge.valueOf(r.getString("effect_knowledge")),
                DispatchKnowledge.valueOf(r.getString("dispatch_knowledge")),
                EffectEvidence.Basis.valueOf(r.getString("basis")),
                List.of((String[]) r.getArray("source_refs").getArray()), r.getTimestamp("observed_at").toInstant(),
                Optional.ofNullable(p).map(v -> "sha256:" + v));
        if (!factDigest(o).equals(r.getString("fact_digest"))) {
            throw failure();
        }
        return o;
    }

    private static String factDigest(Observation o) {
        return sha(
                canonical(Map.of("operationId", o.operationId(), "kind", o.effectKind().name(), "knowledge",
                        o.effectKnowledge().name(), "dispatch", o.dispatchKnowledge().name(), "basis", o
                            .basis()
                            .name(), "sources", o.sourceRefs(), "observedAt", o.observedAt().toString(), "preparedRef",
                        o.preparedRef().orElse(""))));
    }

    private static boolean sameFact(Observation a, Observation b) {
        // Polling wall time is never part of change detection.
        return a.operationId().equals(b.operationId()) && a.effectKind() == b.effectKind()
                && a.effectKnowledge() == b.effectKnowledge() && a.dispatchKnowledge() == b.dispatchKnowledge()
                && a.basis() == b.basis() && a.sourceRefs().equals(b.sourceRefs())
                && a.preparedRef().equals(b.preparedRef());
    }

    static String writeId(PreparedOperation p) {
        if (p instanceof PreparedBusinessOperation business) {
            var target = business.resource();
            var operation = business.operation();
            return "op_" + sha(canonical(Map.of("kind", business.kind(), "authority", target.targetAuthorityId(),
                    "tenant", target.tenantId(), "application", target.applicationId(), "account", target.accountId(),
                    "namespace", target.namespace(), "resource", target.resourceId(), "businessScope", operation.scope(),
                    "businessKey", operation.businessKey())));
        }
        if (!(p instanceof PreparedCall pg)) {
            WorkspaceTarget target = workspaceTarget(p);
            PreparedOperationSource original = p.source();
            return "op_" + sha(canonical(Map.of("kind", p.kind(), "preparedRef", p.digest(),
                    "transactionDomain", original.occurrenceRef().runRef().transactionDomainRef(),
                    "run", original.occurrenceRef().runRef().runId(),
                    "preparationEffect", original.occurrenceRef().effectId(), "sourceToolCallId", original.sourceToolCallId(),
                    "target", Map.of("sessionRef", Map.of("scope", target.sessionRef().scope(), "sessionId", target.sessionRef().sessionId()),
                            "storeId", target.storeId(), "resourceOperationId", target.resourceOperationId(),
                            "planDigest", target.planDigest(), "executionDomainRef", target.executionDomainRef()))));
        }
        BusinessKey key = pg.operation().identity();
        return "op_"
                + sha(
                        canonical(Map.of("kind", "WRITE", "authority", key.targetAuthorityId(), "tenant", key.tenantId(),
                                "application", key.applicationId(), "namespace", key.namespace(), "businessKey",
                                key.businessKey())));
    }

    private PreparedOperation loadPrepared(Connection c, String ref) throws SQLException {
        WireScalars.digest(ref, "preparedRef");
        try (var query = c.prepareStatement(
                "SELECT content,storage_format,plaintext_schema FROM cfa_durable_content WHERE tenant=? AND digest=?")) {
            query.setQueryTimeout(10);
            bind(query, settings.storageNamespaceRef(), ref.substring(7));
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw failure();
                String declared = rows.getString(3);
                String schema = settings.materialProtection().isEmpty() ? PreparedCall.SCHEMA : declared;
                if (!(PreparedCall.SCHEMA.equals(schema) || PreparedWorkspaceMutation.SCHEMA.equals(schema)
                        || PreparedBusinessOperation.SCHEMA.equals(schema))) throw failure();
                byte[] bytes = PostgresMaterialStorage.decodeStored(settings.storageNamespaceRef(), settings.materialProtection(),
                        ref.substring(7), schema, rows.getBytes(1), rows.getString(2), declared);
                PreparedOperation original = PreparedOperations.read(bytes, ref);
                if (settings.materialProtection().isPresent() && !schema.equals(original.schema())) throw failure();
                return original;
            }
        }
    }

    /** Historical source association only. Current disclosure and execution are separate owner decisions. */
    private void verifyPreparedOperation(Connection c, PreparedOperation p) throws SQLException {
        var source = p.source();
        TurnRef turn = source.turnRef();
        SessionBinding binding = SessionBinding.read(load(c, source.sessionBindingRef(), SessionBinding.SCHEMA), source.sessionBindingRef());
        StepMaterial step = StepMaterial.read(load(c, source.stepMaterialRef(), StepMaterial.SCHEMA), source.stepMaterialRef());
        CommandMaterial command = CommandMaterial.read(load(c, step.commandMaterialRef(), CommandMaterial.SCHEMA), step.commandMaterialRef());
        CommandTrust trust = CommandTrust.read(load(c, source.commandTrustRef(), CommandTrust.SCHEMA), source.commandTrustRef());
        ReleaseManifest release = PostgresReleaseMaterials.readTurn(c, settings, turn, source.releaseRef());
        ApprovalPolicyMaterial policy = ApprovalPolicyMaterial.read(load(c, source.approvalPolicyRef(), ApprovalPolicyMaterial.SCHEMA), source.approvalPolicyRef());
        try (var query = c.prepareStatement(
                "SELECT h.profile_ref,h.release_ref,h.session_binding_ref,t.run_id,t.submit_command_id,c.intent_schema,c.intent_bytes,"
                + "c.intent_digest,c.accepted_at,cr.receipt_bytes,cr.receipt_digest,cr.command_id AS create_command_id,"
                + "cr.scope_ref AS create_scope_ref,cr.kind AS create_kind FROM cfa_durable_session_head h "
                + "JOIN cfa_durable_submission t USING(scope_id,session_id) "
                + "JOIN cfa_durable_command c ON c.command_id=t.submit_command_id "
                + "JOIN cfa_durable_command cr ON cr.command_id=h.create_command_id "
                + "WHERE h.scope_id=? AND h.session_id=? AND h.command_scope_ref=? AND t.turn_id=?")) {
            query.setQueryTimeout(10);
            bind(query, domain, turn.sessionRef().sessionId(), turn.sessionRef().scope(), turn.turnId());
            try (var row = query.executeQuery()) {
                if (!row.next() || !source.occurrenceRef().runRef().runId().equals(row.getString("run_id"))
                        || !source.submitCommandRef().commandId().equals(row.getString("submit_command_id"))
                        || !source.releaseRef().equals("sha256:" + row.getString("release_ref"))
                        || !source.sessionBindingRef().equals("sha256:" + row.getString("session_binding_ref"))
                        || !command.acceptedAt().equals(row.getTimestamp("accepted_at").toInstant())) throw failure();
                byte[] receiptBytes = row.getBytes("receipt_bytes");
                if (!sha(receiptBytes).equals(row.getString("receipt_digest"))) throw failure();
                var creation = CommandReceiptReader.read(receiptBytes);
                SessionRef created = creation.result() instanceof CommandReceipt.SessionCreated value ? value.sessionRef()
                        : creation.result() instanceof CommandReceipt.SessionForked value ? value.sessionRef() : null;
                if (!turn.sessionRef().equals(created)
                        || !creation.commandRef().commandId().equals(row.getString("create_command_id"))
                        || !creation.commandRef().scope().equals(row.getString("create_scope_ref"))
                        || !creation.kind().name().equals(row.getString("create_kind"))
                        || !creation.effectiveProfile().digest().equals("sha256:" + row.getString("profile_ref"))) throw failure();
                var profile = creation.effectiveProfile();
                if (!(profile.value().execution() instanceof EffectiveProfile.PgExecution pg)
                        || !source.occurrenceRef().runRef().transactionDomainRef().equals(pg.transactionDomainRef())) throw failure();
                byte[] intent = row.getBytes("intent_bytes");
                if (!sha(intent).equals(row.getString("intent_digest"))) throw failure();
                byte[] request = JSON.writeValueAsBytes(JSON.readTree(intent).get("request"));
                var actor = new CommandIntentInput.IntentActor(trust.actor().issuerId(),
                        trust.actor().subjectId(), CommandIntentInput.ActorKind.valueOf(trust.actor().kind().name()));
                var decoded = SelectedCommandReader.forVersion(row.getString("intent_schema"))
                        .read(StrictJsonReader.read(request, 1_048_576),
                                new CommandReadContext.Submit(turn.sessionRef(), actor, Optional.empty()));
                if (!Arrays.equals(intent, decoded.canonicalIntent().bytes())) throw failure();
                var submitted = (CommandIntentInput.Submit) decoded.input();
                if (!Arrays.equals(load(c, command.requestContent().content().digest(), "opaque-bytes/v1"),
                        CommandIntentCodec.encodeRequest(submitted).bytes())) throw failure();
                if (p instanceof PreparedBusinessOperation business) {
                    MaterialJoins.preparedBusiness(business, step, command, trust, binding, release, submitted, profile, policy);
                } else {
                    WorkspaceTarget target = settings.interactionMaterials().originalWorkspaceTarget(source, source.resourceBindingId());
                    MaterialJoins.preparedWorkspace(p, step, command, trust, binding, release, submitted, profile, policy, target);
                }
                if (row.next()) throw failure();
            }
        }
    }

    private static WorkspaceTarget workspaceTarget(PreparedOperation original) {
        if (original instanceof PreparedWorkspaceMutation mutation) return mutation.target();
        if (original instanceof PreparedWorkspaceCommand command) return command.target();
        throw failure();
    }

    private byte[] load(Connection c, String ref, String schema) throws SQLException {
        return PostgresSessionMaterials.read(c, settings, ref, schema);
    }

    private static Map<String, Object> turnMap(TurnRef t) {
        return Map.of("sessionRef", Map.of("scope", t.sessionRef().scope(), "sessionId", t.sessionRef().sessionId()),
                "turnId", t.turnId());
    }

    private static byte[] canonical(Object v) {
        return PostgresSessionMaterials.canonical(v);
    }

    private static String sha(byte[] bytes) {
        return EvidenceDigests.sha256(bytes);
    }

    private static String timestampText(Instant value) {
        return value == null ? "" : micro(value).toString();
    }

    private static Instant micro(Instant at) {
        return at.truncatedTo(ChronoUnit.MICROS);
    }

    private static RuntimeException failure() {
        return PostgresSessionMaterials.failure();
    }

    private static void bind(PreparedStatement s, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            s.setObject(i + 1, values[i]);
        }
    }
}
