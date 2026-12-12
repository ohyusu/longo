package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import com.alibaba.compileflow.durable.postgres.PostgresAdmissionResult;
import java.sql.Timestamp;
import io.github.ohyusu.longo.durable.admission.DurableAgentReceipt;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException.Failure;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.postgres.PostgresAdmissionWork;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.postgres.PostgresDurableAdmission;
import com.alibaba.compileflow.durable.spi.store.DurableDigests;
import com.alibaba.compileflow.durable.spi.store.DurableEmissionStore;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Same-PostgreSQL admission and immutable Session projection. This service is permanently
 * bound to a Host-authenticated scope. It owns no workers and never runs business code in
 * a transaction. It does not replace the desktop/file Session profile.
 *
 * <p>Version one retains complete admission and publication facts, including NO_SESSION
 * Runs. The CF retention acknowledgement is deliberately not issued automatically:
 * projection settlement is not permission to remove original evidence.</p>
 */
public final class PostgresDurableAgentProtocol {
    private PostgresSessionAuthority sessionAuthority;
    private final String scope;
    private final PostgresDurableStore processes;
    private final PostgresDurableAdmission admission;

    /**
     * Binds admission and projection to one Host-authenticated scope. The borrowed admission
     * owns the only Store and transaction connection source used by this protocol.
     *
     * @param trustedScope scope selected from authenticated identity
     * @param admission borrowed native admission owner supplying the transaction store
     */
    public PostgresDurableAgentProtocol(String trustedScope, PostgresDurableAdmission admission) {
        this.scope = text(trustedScope, "trustedScope");
        this.admission = Objects.requireNonNull(admission, "admission");
        this.processes = admission.store();
    }

    void attachSessionAuthority(PostgresSessionAuthority authority) {
        if (sessionAuthority != null) {
            throw new IllegalStateException("Session authority is already bound");
        }
        sessionAuthority = Objects.requireNonNull(authority, "authority");
    }

    boolean hasSessionAuthority() {
        return sessionAuthority != null;
    }

    PostgresSessionAuthority sessionAuthority() {
        return Objects.requireNonNull(sessionAuthority);
    }

    /**
     * Returns the immutable authenticated scope bound to this protocol.
     *
     * @return scope identity used for every retained admission and Session fact
     */
    public String scope() {
        return scope;
    }

    /**
     * A caller-supplied Session branch identity and fixed input horizon.
     */
    public record SessionTarget(String sessionId, long expectedHead) {
        /**
         * Validates the selected Session and nonnegative admission horizon.
         *
         * @param sessionId exact Session branch identity
         * @param expectedHead Session head required when admission commits
         */
        public SessionTarget {
            sessionId = text(sessionId, "sessionId");
            if (expectedHead < 0) {
                throw new IllegalArgumentException("Expected head must be nonnegative");
            }
        }
    }

    /**
     * Already encoded input plus a fully prepared native Run; preparation may safely create immutable orphans.
     */
    public record PreparedAdmission(PostgresDurableAdmission.Prepared run, DurableStore.Emission input,
            Optional<io.github.ohyusu.longo.durable.DurableAgentManagedPreparedStart> managed) {
        public PreparedAdmission(PostgresDurableAdmission.Prepared run, DurableStore.Emission input) {
            this(run, input, Optional.empty());
        }
        /**
         * Requires both native admission data and its exact input fact.
         *
         * @param run fully prepared native Run, not yet proof of committed admission
         * @param input encoded input retained atomically with admission
         */
        public PreparedAdmission {
            Objects.requireNonNull(run, "run");
            Objects.requireNonNull(input, "input");
            managed = Objects.requireNonNull(managed, "managed");
            managed.ifPresent(value -> {
                if (!run.runId().value().equals(value.foreground().runId().value()))
                    throw new IllegalArgumentException("Managed admission belongs to another Run");
            });
        }
    }

    /**
     * Immutable Session fact with explicit admission, emission or mutation provenance.
     *
     * @param position one-based position in this Session prefix
     * @param originKind retained provenance kind: INPUT, EMISSION or MUTATION
     * @param runId originating Run, or null for an application mutation
     * @param emissionSequence Run-local sequence for an emission, otherwise null
     * @param requestId mutation request identity, otherwise null
     * @param fact schema-qualified exact retained payload
     */
    public record SessionFact(long position, String originKind, ProcessRunId runId, Long emissionSequence,
            String requestId, DurableStore.Emission fact) {}

    /**
     * Returns a prior receipt before calling prepare, resolving aliases or checking the current gate.
     * canonicalIntent must contain the original request semantics, including the requested Session
     * and expected head. Exact bytes, not merely their digest, decide request equivalence.
     *
     * @param requestId stable request identity within this scope
     * @param canonicalIntent exact original request semantics encoded as nonempty bounded bytes
     * @param target optional Session identity and required append head
     * @param prepare preparation invoked outside the transaction only when no prior receipt is found
     * @return immutable original admission receipt for newly committed or identically replayed intent
     */
    public DurableAgentReceipt submit(String requestId, byte[] canonicalIntent, Optional<SessionTarget> target,
            Supplier<PreparedAdmission> prepare) {
        if (hasSessionAuthority()) {
            throw new IllegalStateException("Session commands require the command authority");
        }
        String key = text(requestId, "requestId");
        byte[] intent = intent(canonicalIntent);
        Optional<SessionTarget> session = Objects.requireNonNull(target, "target");
        Optional<DurableAgentReceipt> prior = lookup(key, intent);
        if (prior.isPresent()) {
            return requireTarget(prior.orElseThrow(), session);
        }
        PreparedAdmission prepared =
                Objects.requireNonNull(Objects.requireNonNull(prepare, "prepare").get(), "prepared");
        try {
            return transaction(connection -> {
                if (session.isPresent()) {
                    lockHead(connection, session.orElseThrow().sessionId());
                }
                lockRequest(connection, key);
                Optional<DurableAgentReceipt> raced = lookup(connection, key, intent);
                if (raced.isPresent()) {
                    return requireTarget(raced.orElseThrow(), session);
                }
                requireNoSubmission(connection, key);
                if (session.isPresent()) {
                    requireNoQueuedInput(connection, session.orElseThrow().sessionId());
                }
                return admitPrepared(connection, key, intent, session, prepared);
            });
        } catch (DurableAgentProtocolException failure) {
            return resolveOriginal(failure,
                    () -> lookup(key, intent).map(receipt -> requireTarget(receipt, session)));
        }
    }

    /**
     * Replays the original immutable admission receipt, regardless of later projection or settlement.
     *
     * @param requestId original request identity within this scope
     * @param canonicalIntent exact original request bytes used to verify equivalence
     * @return original receipt, or empty when no retained admission is found
     */
    public Optional<DurableAgentReceipt> lookup(String requestId, byte[] canonicalIntent) {
        String key = text(requestId, "requestId");
        byte[] intent = intent(canonicalIntent);
        return transaction(connection -> lookup(connection, key, intent));
    }

    /**
     * Reads current projection and settlement facts for a scope-owned admission.
     *
     * @param runId native Run identity to inspect
     * @return current receipt, or empty without disclosing another scope's admission
     */
    public Optional<DurableAgentReceipt> inspect(ProcessRunId runId) {
        Objects.requireNonNull(runId, "runId");
        return transaction(connection -> readRun(connection, runId, false));
    }

    /**
     * Checks ownership without exposing whether an unknown identity exists in another scope.
     *
     * @param runId native Run identity that must belong to this scope
     * @return current scope-owned admission receipt
     */
    public DurableAgentReceipt requireRun(ProcessRunId runId) {
        Objects.requireNonNull(runId, "runId");
        return transaction(connection -> requireRun(connection, runId));
    }

    DurableAgentReceipt requireRun(Connection connection, ProcessRunId runId) throws SQLException {
        Objects.requireNonNull(runId, "runId");
        return readRun(connection, runId, false)
                .orElseThrow(() -> fail(Failure.NOT_FOUND, "Run is unavailable in this scope"));
    }

    /**
     * Projects at most 256 accepted facts. The final append, cursor, settlement and gate release
     * share one transaction. CF is only read here; there is no CF Run -> Session lock inversion.
     *
     * @param runId scope-owned Run whose accepted facts are projected
     * @param batchSize maximum accepted facts to project, from 1 through 256
     * @return receipt with the committed projection and settlement state
     */
    public DurableAgentReceipt project(ProcessRunId runId, int batchSize) {
        if (batchSize < 1 || batchSize > 256) {
            throw new IllegalArgumentException("Projection batch must be 1..256");
        }
        DurableAgentReceipt known = requireRun(runId);
        return transaction(connection -> {
            if (known.sessionId() != null) {
                lockHead(connection, known.sessionId());
            }
            if (hasSessionAuthority()) {
                try (var lock = connection.prepareStatement(
                        "SELECT request_id FROM cfa_durable_submission WHERE scope_id=? AND run_id=? FOR UPDATE")) {
                    lock.setString(1, scope);
                    lock.setObject(2, uuid(runId));
                    try (var row = lock.executeQuery()) {
                        if (!row.next()) throw fail(Failure.PROTOCOL_CONFLICT, "Original Turn is unavailable");
                    }
                }
            }
            DurableAgentReceipt current =
                    readRun(connection, runId, true).orElseThrow(() -> fail(Failure.NOT_FOUND, "Run is unavailable"));
            if (hasSessionAuthority() && current.sessionId() != null) {
                sessionAuthority.refreshEffects(connection, runId);
            }
            if (current.settled() && (!hasSessionAuthority() || settlementReleased(connection, runId))) {
                return current;
            }
            long cursor = current.projectedSequence();
            Optional<PostgresSessionPublication.Cut> publication = hasSessionAuthority()
                    ? sessionAuthority.publicationCut(connection, runId) : Optional.empty();
            long position = publication.map(PostgresSessionPublication.Cut::historyHead)
                    .orElseGet(() -> 0L);
            if (publication.isEmpty()) position = current.sessionId() == null ? 0 : head(connection, current.sessionId());
            if (current.sessionId() != null && position != Math.addExact(current.inputPosition(), cursor)) {
                throw fail(Failure.PROTOCOL_CONFLICT, "Session head is outside its admitted prefix");
            }
            DurableEmissionStore.EmissionPage page;
            try {
                page = processes.listEmissions(connection, runId, cursor, batchSize);
            } catch (IllegalArgumentException corruption) {
                throw new DurableAgentProtocolException(Failure.PROTOCOL_CONFLICT, "Publication fact or seal is corrupt",
                        corruption);
            }
            if (publication.isPresent() && (page.sealedSequence() == null
                    || page.sealedSequence() != cursor || publication.orElseThrow().sequence() != cursor
                    || page.lastSequence() != cursor || !page.items().isEmpty())) {
                throw fail(Failure.PROTOCOL_CONFLICT, "Released publication cannot change its accepted prefix");
            }
            if (page.lastSequence() < cursor || page.items().isEmpty() && page.lastSequence() > cursor) {
                throw fail(Failure.PROTOCOL_CONFLICT, "Publication prefix has a gap");
            }
            for (var emission : page.items()) {
                if (emission.sequence() != cursor + 1) {
                    throw fail(Failure.PROTOCOL_CONFLICT, "Publication prefix has a gap");
                }
                if (current.sessionId() != null) {
                    position = Math.addExact(position, 1);
                    append(connection, current.sessionId(), position, "EMISSION", runId, emission.sequence(), null, null,
                            new DurableStore.Emission(emission.schema(), emission.payload()));
                }
                cursor = emission.sequence();
            }
            if (current.sessionId() != null && publication.isEmpty()) {
                updateHead(connection, current.sessionId(), position);
            }
            if (hasSessionAuthority() && publication.isEmpty() && page.finalSequence() == null
                    && page.sealedSequence() != null && cursor == page.sealedSequence()) {
                sessionAuthority.publishProjection(connection, runId, cursor);
                publication = sessionAuthority.publicationCut(connection, runId);
            }
            boolean settled = page.finalSequence() != null && cursor == page.finalSequence();
            boolean release = settled;
            if (hasSessionAuthority()) {
                if (settled) {
                    try {
                        sessionAuthority.completeProjection(connection, runId, cursor, page.status().name());
                    } catch (SessionAuthorityException pending) {
                        if (pending.reason() != SessionAuthorityException.Reason.NOT_QUIESCENT) {
                            throw pending;
                        }
                        release = false;
                        if (cursor != current.projectedSequence() || !current.settled()) {
                            sessionAuthority.recordProjection(connection, runId, cursor);
                        }
                    }
                } else if (cursor != current.projectedSequence() && publication.isEmpty()) {
                    sessionAuthority.recordProjection(connection, runId, cursor);
                }
            }
            try (PreparedStatement update = connection.prepareStatement(
                    settled
                    ? "UPDATE cfa_durable_admission SET projected_seq=?,settled_final_seq=?,terminal_kind=?,"
                    + "settled_at=COALESCE(settled_at,clock_timestamp()),released_at="
                    + (release ? "clock_timestamp()" : "NULL") + " WHERE scope_id=? AND run_id=? "
                    + "AND released_at IS NULL"
                    : "UPDATE cfa_durable_admission SET projected_seq=? WHERE scope_id=? AND run_id=? AND "
                    + "released_at IS NULL")) {
                update.setLong(1, cursor);
                if (settled) {
                    update.setLong(2, cursor);
                    update.setString(3, page.status().name());
                    update.setString(4, scope);
                    update.setObject(5, uuid(runId));
                } else {
                    update.setString(2, scope);
                    update.setObject(3, uuid(runId));
                }
                if (update.executeUpdate() != 1) {
                    throw fail(Failure.PROTOCOL_CONFLICT, "Projection lost its gate");
                }
            }
            return readRun(connection, runId, false).orElseThrow();
        });
    }

    /**
     * Discovers rebuildable projection work after restart; it grants no Process execution authority.
     *
     * @param limit maximum discovered Runs, from 1 through 256
     * @return scope-owned Run identities requiring projection or settlement work
     */
    public List<ProcessRunId> pendingProjection(int limit) {
        return pendingProjectionAfter(null, limit);
    }

    /**
     * Stable traversal for fair bounded sweeps. A null cursor starts a new pass.
     *
     * @param afterRunId exclusive Run identity cursor, or null to start a pass
     * @param limit maximum discovered Runs, from 1 through 256
     * @return pending Run identities in stable order
     */
    public List<ProcessRunId> pendingProjectionAfter(ProcessRunId afterRunId, int limit) {
        return pendingProjectionInCycle(afterRunId, null, limit);
    }

    Instant beginProjectionCycle() {
        return transaction(connection -> {
            try (var query = connection.createStatement();
                    var rows = query.executeQuery("SELECT clock_timestamp()")) {
                rows.next();
                return rows.getTimestamp(1).toInstant();
            }
        });
    }

    List<ProcessRunId> pendingProjectionInCycle(ProcessRunId afterRunId, Instant acceptedThrough, int limit) {
        return pendingProjectionInCycle(afterRunId, acceptedThrough, limit, PostgresExecutionRouting.untagged());
    }

    List<ProcessRunId> pendingProjectionInCycle(ProcessRunId afterRunId, Instant acceptedThrough, int limit,
            PostgresExecutionRouting routing) {
        if (limit < 1 || limit > 256) {
            throw new IllegalArgumentException("Projection discovery limit must be 1..256");
        }
        return transaction(connection -> {
            List<ProcessRunId> runs = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT a.run_id FROM cfa_durable_admission a JOIN public.cf_durable_run r ON r.run_id=a.run_id "
                    + "WHERE a.scope_id=? AND "
                    + (hasSessionAuthority()
                    ? "(a.released_at IS NULL OR EXISTS(SELECT 1 FROM cfa_durable_session_effect_revision e "
                    + "JOIN cfa_durable_session_turn_effect te USING(scope_id,session_id,operation_id) "
                    + "JOIN cfa_durable_submission t ON t.scope_id=te.scope_id AND t.session_id=te.session_id AND t.turn_id=te.turn_id "
                    + "WHERE t.run_id=a.run_id AND e.effect_knowledge='UNKNOWN' AND NOT EXISTS(SELECT 1 FROM cfa_durable_session_effect_revision newer "
                    + "WHERE newer.scope_id=e.scope_id AND newer.session_id=e.session_id AND newer.operation_id=e.operation_id AND newer.revision>e.revision))) "
                    : "a.released_at IS NULL AND (r.last_emission_seq>a.projected_seq OR r.final_emission_seq IS "
                    + "NOT NULL) ") + (afterRunId == null ? "" : "AND a.run_id>? ")
                    + (acceptedThrough == null ? "" : "AND a.accepted_at<=? ") + "AND " + routing.runPredicate("r")
                    + " ORDER BY a.run_id LIMIT ?")) {
                int index = 1;
                query.setString(index++, scope);
                if (afterRunId != null) {
                    query.setObject(index++, uuid(afterRunId));
                }
                if (acceptedThrough != null) {
                    query.setTimestamp(index++, Timestamp.from(acceptedThrough));
                }
                index = routing.bind(query, index);
                query.setInt(index, limit);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        runs.add(new ProcessRunId(rows.getObject(1, UUID.class).toString()));
                    }
                }
            }
            return List.copyOf(runs);
        });
    }

    /**
     * Captures an idle append horizon before expensive preparation. This is only a preflight;
     * final admission still checks both the gate and the exact head in its committing transaction.
     *
     * @param sessionId Session whose idle append horizon is checked
     * @return observed append head; this value reserves no writer or admission
     */
    public long readySessionHead(String sessionId) {
        String id = text(sessionId, "sessionId");
        return transaction(connection -> {
            lockHead(connection, id);
            requireIdle(connection, id);
            requireNoQueuedInput(connection, id);
            return head(connection, id);
        });
    }

    /**
     * Reads the current committed Session head without reserving the Session.
     *
     * @param sessionId Session identity within this scope
     * @return current head, or zero when no facts have been appended
     */
    public long sessionHead(String sessionId) {
        String id = text(sessionId, "sessionId");
        return transaction(connection -> head(connection, id));
    }

    long sessionHead(Connection connection, String sessionId) throws SQLException {
        return head(connection, text(sessionId, "sessionId"));
    }

    /**
     * Reads committed facts in ascending order without a fixed upper snapshot bound.
     *
     * @param sessionId Session identity within this scope
     * @param afterPosition exclusive nonnegative position cursor
     * @param limit maximum facts returned, from 1 through 256
     * @return immutable page of exact retained facts
     */
    public List<SessionFact> sessionFacts(String sessionId, long afterPosition, int limit) {
        return sessionFacts(sessionId, afterPosition, Long.MAX_VALUE, limit);
    }

    /**
     * Reads an immutable prefix; later appends cannot enter this page.
     *
     * @param sessionId Session identity within this scope
     * @param afterPosition exclusive nonnegative lower position
     * @param throughPosition inclusive upper snapshot position, at least the lower position
     * @param limit maximum facts returned, from 1 through 256
     * @return immutable page in ascending position order
     */
    public List<SessionFact> sessionFacts(String sessionId, long afterPosition, long throughPosition, int limit) {
        return readSessionFacts(sessionId, afterPosition, throughPosition, limit, false);
    }

    /**
     * Reads newest facts first, bounded by an exclusive immutable upper position.
     *
     * @param sessionId Session identity within this scope
     * @param beforePosition exclusive positive upper position
     * @param limit maximum facts returned, from 1 through 256
     * @return immutable page in descending position order
     */
    public List<SessionFact> sessionFactsBefore(String sessionId, long beforePosition, int limit) {
        if (beforePosition < 1) {
            throw new IllegalArgumentException("beforePosition must be positive");
        }
        return readSessionFacts(sessionId, 0, beforePosition - 1, limit, true);
    }

    List<SessionFact> sessionFactsBefore(Connection connection, String sessionId, long beforePosition, int limit)
            throws SQLException {
        if (beforePosition < 1) {
            throw new IllegalArgumentException("beforePosition must be positive");
        }
        String id = validateSessionPage(sessionId, 0, beforePosition - 1, limit);
        return readSessionFacts(connection, id, 0, beforePosition - 1, limit, true);
    }

    private List<SessionFact> readSessionFacts(String sessionId, long afterPosition, long throughPosition, int limit,
            boolean newestFirst) {
        String id = validateSessionPage(sessionId, afterPosition, throughPosition, limit);
        return transaction(connection -> readSessionFacts(connection, id, afterPosition, throughPosition, limit, newestFirst));
    }

    private static String validateSessionPage(String sessionId, long afterPosition, long throughPosition, int limit) {
        String id = text(sessionId, "sessionId");
        if (afterPosition < 0 || throughPosition < afterPosition || limit < 1 || limit > 256) {
            throw new IllegalArgumentException("Invalid Session page");
        }
        return id;
    }

    private List<SessionFact> readSessionFacts(Connection connection, String id, long afterPosition,
            long throughPosition, int limit, boolean newestFirst) throws SQLException {
        List<SessionFact> facts = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT position,origin_kind,run_id,emission_seq,request_id,schema_id,payload,digest FROM "
                + "cfa_durable_session_fact WHERE scope_id=? AND session_id=? AND position>? AND position<=? ORDER BY "
                + "position " + (newestFirst ? "DESC " : "ASC ") + "LIMIT ?")) {
            query.setString(1, scope);
            query.setString(2, id);
            query.setLong(3, afterPosition);
            query.setLong(4, throughPosition);
            query.setInt(5, limit);
            query.setFetchSize(1);
            long pageBytes = 0;
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    byte[] payload = rows.getBytes(7);
                    if (!facts.isEmpty() && pageBytes + payload.length > 4L * 1024 * 1024) {
                        break;
                    }
                    pageBytes += payload.length;
                    if (!DurableDigests.sha256(payload).equals(rows.getString(8))) {
                        throw fail(Failure.PROTOCOL_CONFLICT, "Session fact digest mismatch");
                    }
                    UUID run = rows.getObject(3, UUID.class);
                    facts.add(
                            new SessionFact(rows.getLong(1), rows.getString(2),
                                    run == null ? null : new ProcessRunId(run.toString()), (Long) rows.getObject(4),
                                    rows.getString(5),
                                    new DurableStore.Emission(rows.getString(6),
                                            DurableStore.Envelope.fromStoredBytes(payload))));
                }
            }
        }
        return List.copyOf(facts);
    }

    /**
     * Appends an explicit edit/resolution as a new immutable fact, in a distinct idempotency namespace.
     *
     * @param requestId stable mutation identity within this scope
     * @param target Session identity and exact expected append head
     * @param canonicalIntent exact original mutation semantics
     * @param fact new schema-qualified fact; no prior fact is rewritten
     * @return newly committed or identically replayed mutation fact
     */
    public SessionFact mutate(String requestId, SessionTarget target, byte[] canonicalIntent,
            DurableStore.Emission fact) {
        if (hasSessionAuthority()) {
            throw new IllegalStateException("Session commands require the command authority");
        }
        String key = text(requestId, "requestId");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(fact, "fact");
        byte[] intent = intent(canonicalIntent);
        try {
            return transaction(connection -> {
                Optional<SessionFact> old = mutation(connection, key, target, intent, fact);
                if (old.isPresent()) {
                    return old.orElseThrow();
                }
                lockHead(connection, target.sessionId());
                old = mutation(connection, key, target, intent, fact);
                if (old.isPresent()) {
                    return old.orElseThrow();
                }
                requireIdle(connection, target.sessionId());
                if (head(connection, target.sessionId()) != target.expectedHead()) {
                    throw fail(Failure.HEAD_CONFLICT, "Session head changed");
                }
                long next = Math.addExact(target.expectedHead(), 1);
                append(connection, target.sessionId(), next, "MUTATION", null, null, key, intent, fact);
                updateHead(connection, target.sessionId(), next);
                return new SessionFact(next, "MUTATION", null, null, key, fact);
            });
        } catch (DurableAgentProtocolException failure) {
            return resolveOriginal(failure,
                    () -> transaction(connection -> mutation(connection, key, target, intent, fact)));
        }
    }

    DurableAgentReceipt admitPrepared(Connection connection, String key, byte[] intent, Optional<SessionTarget> session,
            PreparedAdmission prepared) throws SQLException {
        Long position = null;
        String sessionId = session.map(SessionTarget::sessionId).orElse(null);
        if (session.isPresent()) {
            SessionTarget requested = session.orElseThrow();
            requireIdle(connection, requested.sessionId());
            long currentHead = head(connection, requested.sessionId());
            if (currentHead != requested.expectedHead()) {
                throw fail(Failure.HEAD_CONFLICT, "Session head changed");
            }
            position = Math.addExact(currentHead, 1);
        }
        // Validate the candidate's engine owner and stage native facts before publishing any receipt or INPUT.
        // All effects remain in the caller-owned transaction and roll back together on subsequent failure.
        admission.stage(connection, prepared.run(), true);
        if (hasSessionAuthority()) {
            sessionAuthority.insertBinding(connection, key, prepared.run().runId(), position);
            if (prepared.managed().isPresent()) {
                var managed = prepared.managed().orElseThrow();
                if (managed.child().isPresent())
                    sessionAuthority.bindChildController(connection, key, managed.childOrigin());
                if (managed.context().isPresent())
                    sessionAuthority.bindContextController(connection, key, managed.contextOrigin());
            }
        } else {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO cfa_durable_admission(scope_id,request_id,run_id,canonical_intent,session_id,"
                    + "input_position) VALUES (?,?,?,?,?,?)")) {
                insert.setString(1, scope);
                insert.setString(2, key);
                insert.setObject(3, uuid(prepared.run().runId()));
                insert.setBytes(4, intent);
                insert.setString(5, sessionId);
                insert.setObject(6, position);
                insert.executeUpdate();
            }
        }
        if (sessionId != null) {
            append(connection, sessionId, position, "INPUT", prepared.run().runId(), null, null, null, prepared.input());
            updateHead(connection, sessionId, position);
        }
        return lookup(connection, key, intent).orElseThrow();
    }

    void lockRequest(Connection connection, String key) throws SQLException {
        // Hash collisions only serialize unrelated requests; exact stored bytes still decide identity.
        try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?,0))")) {
            lock.setString(1, scope.length() + ":" + scope + key);
            lock.execute();
        }
    }

    void requireNoSubmission(Connection connection, String key) throws SQLException {
        try (PreparedStatement query =
                connection.prepareStatement("SELECT 1 FROM cfa_durable_submission WHERE scope_id=? AND request_id=?")) {
            query.setString(1, scope);
            query.setString(2, key);
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next()) {
                    throw fail(Failure.INTENT_CONFLICT, "Request identity belongs to a queued submission");
                }
            }
        }
    }

    private void requireNoQueuedInput(Connection connection, String sessionId) throws SQLException {
        if (hasSessionAuthority()) {
            sessionAuthority().expire(connection, sessionId);
        } else {
            PostgresDurableSubmissionQueue.expire(connection, scope, sessionId);
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND state IN ('PENDING','QUEUED')")) {
            query.setString(1, scope);
            query.setString(2, sessionId);
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next()) {
                    throw fail(Failure.QUEUE_PENDING, "Earlier accepted input must be applied first");
                }
            }
        }
    }

    private Optional<SessionFact> mutation(Connection connection, String key, SessionTarget target, byte[] intent,
            DurableStore.Emission fact) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT session_id,position,canonical_intent,schema_id,payload,digest FROM cfa_durable_"
                + "session_fact WHERE scope_id=? AND origin_kind='MUTATION' AND request_id=?")) {
            query.setString(1, scope);
            query.setString(2, key);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                if (!DurableDigests.sha256(rows.getBytes(5)).equals(rows.getString(6))) {
                    throw fail(Failure.PROTOCOL_CONFLICT, "Mutation fact digest mismatch");
                }
                if (!target.sessionId().equals(rows.getString(1)) || rows.getLong(2) != target.expectedHead() + 1
                        || !Arrays.equals(intent, rows.getBytes(3)) || !fact.schema().equals(rows.getString(4))
                        || !Arrays.equals(fact.payload().bytes(), rows.getBytes(5))) {
                    throw fail(Failure.INTENT_CONFLICT, "Mutation identity has different intent");
                }
                return Optional.of(new SessionFact(rows.getLong(2), "MUTATION", null, null, key, fact));
            }
        }
    }

    Optional<DurableAgentReceipt> lookup(Connection connection, String key, byte[] intent) throws SQLException {
        try (PreparedStatement query =
                connection.prepareStatement("SELECT * FROM cfa_durable_admission WHERE scope_id=? AND request_id=?")) {
            query.setString(1, scope);
            query.setString(2, key);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                if (!Arrays.equals(intent, rows.getBytes("canonical_intent"))) {
                    throw fail(Failure.INTENT_CONFLICT, "Request identity has different intent");
                }
                DurableAgentReceipt current = receipt(rows);
                return Optional.of(
                        new DurableAgentReceipt(current.scope(), current.requestId(), current.runId(),
                                current.sessionId(), current.inputPosition(), current.acceptedAt(), 0, null, null, null));
            }
        }
    }

    private Optional<DurableAgentReceipt> readRun(Connection connection, ProcessRunId runId, boolean lock)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT * FROM cfa_durable_admission WHERE scope_id=? AND run_id=?" + (lock ? " FOR UPDATE" : ""))) {
            query.setString(1, scope);
            query.setObject(2, uuid(runId));
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? Optional.of(receipt(rows)) : Optional.empty();
            }
        }
    }

    private DurableAgentReceipt receipt(ResultSet rows) throws SQLException {
        var settled = rows.getTimestamp("settled_at");
        return new DurableAgentReceipt(scope, rows.getString("request_id"),
                new ProcessRunId(rows.getObject("run_id", UUID.class).toString()), rows.getString("session_id"),
                (Long) rows.getObject("input_position"), rows.getTimestamp("accepted_at").toInstant(),
                rows.getLong("projected_seq"), (Long) rows.getObject("settled_final_seq"),
                rows.getString("terminal_kind"), settled == null ? null : settled.toInstant());
    }

    void lockHead(Connection connection, String sessionId) throws SQLException {
        if (!hasSessionAuthority()) {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO cfa_durable_session_head(scope_id,session_id) VALUES (?,?) ON CONFLICT DO NOTHING")) {
                insert.setString(1, scope);
                insert.setString(2, sessionId);
                insert.executeUpdate();
            }
        }
        // Serialize non-key Session changes while allowing FK key-share references from another
        // Session holding Memory/Context locks. Session identity keys are immutable.
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT head_position FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? FOR NO KEY UPDATE")) {
            query.setString(1, scope);
            query.setString(2, sessionId);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw fail(Failure.PROTOCOL_CONFLICT, "Missing Session head");
                }
            }
        }
    }

    long head(Connection connection, String sessionId) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT head_position FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?")) {
            query.setString(1, scope);
            query.setString(2, sessionId);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        }
    }

    private void updateHead(Connection connection, String sessionId, long position) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE cfa_durable_session_head SET head_position=? WHERE scope_id=? AND session_id=?")) {
            update.setLong(1, position);
            update.setString(2, scope);
            update.setString(3, sessionId);
            if (update.executeUpdate() != 1) {
                throw fail(Failure.PROTOCOL_CONFLICT, "Session head disappeared");
            }
        }
    }

    /** Immutable boundary reusable by history; it grants neither native settlement nor retention release. */
    List<io.github.ohyusu.longo.api.message.AgentMessage> forkHistory(String session, SessionFact fact, long maximumBytes, int maximumFacts) {
        if (!hasSessionAuthority()) throw fail(Failure.PROTOCOL_CONFLICT, "Fork requires the original Session authority");
        return transaction(connection -> forkHistory(connection, session, fact, maximumBytes, maximumFacts));
    }

    List<io.github.ohyusu.longo.api.message.AgentMessage> forkHistory(Connection connection, String session,
            SessionFact fact, long maximumBytes, int maximumFacts) throws SQLException {
        if (!hasSessionAuthority()) throw fail(Failure.PROTOCOL_CONFLICT, "Fork requires the original Session authority");
        return sessionAuthority.forkHistory(connection, session, fact, maximumBytes, maximumFacts);
    }

    long historyPublicationSequence(ProcessRunId runId) {
        return transaction(connection -> historyPublicationSequence(connection, runId));
    }

    long historyPublicationSequence(Connection connection, ProcessRunId runId) throws SQLException {
        DurableAgentReceipt current = readRun(connection, runId, false)
                .orElseThrow(() -> fail(Failure.NOT_FOUND, "Run is unavailable"));
        if (current.settled()) return current.settledFinalSequence();
        if (hasSessionAuthority()) {
            var cut = sessionAuthority.publicationCut(connection, runId);
            if (cut.isPresent()) {
                var value = cut.orElseThrow();
                if (current.inputPosition() == null || value.sequence() != current.projectedSequence()
                        || value.historyHead() != Math.addExact(current.inputPosition(), value.sequence()))
                    throw fail(Failure.PROTOCOL_CONFLICT, "Publication differs from its admitted prefix");
                return value.sequence();
            }
        }
        throw fail(Failure.SESSION_BUSY, "Session Run has no complete reusable publication");
    }

    private boolean settlementReleased(Connection connection, ProcessRunId runId) throws SQLException {
        try (var query =
                connection.prepareStatement(
                        "SELECT released_at FROM cfa_durable_admission WHERE scope_id=? AND run_id=?")) {
            query.setString(1, scope);
            query.setObject(2, uuid(runId));
            try (var rows = query.executeQuery()) {
                return rows.next() && rows.getTimestamp(1) != null;
            }
        }
    }

    void requireIdle(Connection connection, String sessionId) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM cfa_durable_admission WHERE scope_id=? AND session_id=? AND "
                + (hasSessionAuthority() ? "publication_released_at" : "released_at") + " IS NULL")) {
            query.setString(1, scope);
            query.setString(2, sessionId);
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next()) {
                    throw fail(Failure.SESSION_BUSY, "Session already has an active Run");
                }
            }
        }
    }

    private void append(Connection connection, String sessionId, long position, String kind, ProcessRunId runId,
            Long sequence, String request, byte[] intent, DurableStore.Emission fact) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO cfa_durable_session_fact(scope_id,session_id,position,origin_kind,run_id,"
                + "emission_seq,request_id,canonical_intent,schema_id,payload,digest) VALUES (?,?,?,?,?,?,?,?"
                + ",?,?,?)")) {
            insert.setString(1, scope);
            insert.setString(2, sessionId);
            insert.setLong(3, position);
            insert.setString(4, kind);
            insert.setObject(5, runId == null ? null : uuid(runId));
            insert.setObject(6, sequence);
            insert.setString(7, request);
            insert.setBytes(8, intent);
            insert.setString(9, fact.schema());
            insert.setBytes(10, fact.payload().bytes());
            insert.setString(11, DurableDigests.sha256(fact.payload().bytes()));
            insert.executeUpdate();
        }
    }

    <T> T transaction(PostgresAdmissionWork<T> work) {
        var result = admission.inTransaction(connection -> {
            // Transaction-local compatibility protocol. The xid prevents a pooled/session marker
            // from granting an old writer access to registered command delivery facts.
            try (var marker = connection.prepareStatement(
                    "SELECT set_config('cfa.pause_protocol','1',true),set_config('cfa.execution_protocol','1',true),"
                    + "set_config('cfa.execution_protocol_xid',pg_current_xact_id()::text,true)")) {
                marker.execute();
            }
            return work.execute(connection);
        });
        if (result instanceof PostgresAdmissionResult.Committed<T> committed) {
            return committed.value();
        }
        if (result instanceof PostgresAdmissionResult.RolledBack<T> rolledBack) {
            Throwable cause = rolledBack.failure().cause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new DurableAgentProtocolException(Failure.STORE_UNAVAILABLE,
                    "PostgreSQL authority transaction did not commit", cause);
        }
        var unknown = (PostgresAdmissionResult.OutcomeUnknown<T>) result;
        if (hasSessionAuthority()) {
            throw new SessionAuthorityException(SessionAuthorityException.Reason.OUTCOME_UNKNOWN,
                    unknown.failure().cause());
        }
        throw new DurableAgentProtocolException(Failure.OUTCOME_UNKNOWN,
                "PostgreSQL protocol transaction outcome is unknown", unknown.failure().cause());
    }

    /**
     * Resolves an original decision after the attempted transaction has ended. This only reads
     * retained facts: it never repeats preparation or the transaction callback. An unavailable
     * resolution cannot turn an unknown commit into a known rollback.
     */
    <T> T resolveOriginal(DurableAgentProtocolException failure, Supplier<Optional<T>> lookup) {
        if (failure.failure() != Failure.STORE_UNAVAILABLE && failure.failure() != Failure.OUTCOME_UNKNOWN) {
            throw failure;
        }
        try {
            Optional<T> original = lookup.get();
            if (original.isPresent()) {
                return original.orElseThrow();
            }
        } catch (RuntimeException resolutionFailure) {
            if (resolutionFailure instanceof DurableAgentProtocolException conflict
                    && conflict.failure() == Failure.INTENT_CONFLICT) {
                throw conflict;
            }
            if (resolutionFailure != failure) {
                failure.addSuppressed(resolutionFailure);
            }
        }
        throw failure;
    }

    private static DurableAgentReceipt requireTarget(DurableAgentReceipt receipt, Optional<SessionTarget> target) {
        String session = target.map(SessionTarget::sessionId).orElse(null);
        Long position = target
            .map(value -> Math.addExact(value.expectedHead(), 1))
            .orElse(null);
        if (!Objects.equals(receipt.sessionId(), session) || !Objects.equals(receipt.inputPosition(), position)) {
            throw fail(Failure.INTENT_CONFLICT, "Request identity has a different Session horizon");
        }
        return receipt;
    }

    private static UUID uuid(ProcessRunId id) {
        return UUID.fromString(id.value());
    }

    private static DurableAgentProtocolException fail(Failure failure, String message) {
        return new DurableAgentProtocolException(failure, message);
    }

    private static String text(String value, String name) {
        if (value == null || value.isBlank() || value.length() > 160) {
            throw new IllegalArgumentException(name + " must be bounded text");
        }
        return value;
    }

    private static byte[] intent(byte[] value) {
        Objects.requireNonNull(value, "canonicalIntent");
        if (value.length == 0 || value.length > 1048576) {
            throw new IllegalArgumentException("Intent must contain 1..1048576 bytes");
        }
        return value.clone();
    }
}
