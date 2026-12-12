package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.admission.DurableAgentSubmission;
import io.github.ohyusu.longo.durable.admission.DurableAgentSubmission.Request;
import io.github.ohyusu.longo.durable.admission.DurableAgentSubmission.State;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException.Failure;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol.PreparedAdmission;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol.SessionTarget;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistent input acceptance and FIFO application, owned by Longo rather than the CF scheduler.
 * Preparation happens outside transactions using a fixed Candidate. No lease or execution state
 * is introduced: promotion atomically binds the accepted input to one ordinary CF admission.
 */
public final class PostgresDurableSubmissionQueue {
    private final PostgresDurableAgentProtocol protocol;
    private final PostgresExecutionRouting executionRouting;

    /**
     * Creates a queue borrowing one scope-bound admission protocol.
     *
     * @param protocol borrowed transaction and admission authority
     */
    public PostgresDurableSubmissionQueue(PostgresDurableAgentProtocol protocol) {
        this(protocol, PostgresExecutionRouting.untagged());
    }

    PostgresDurableSubmissionQueue(PostgresDurableAgentProtocol protocol, PostgresExecutionRouting executionRouting) {
        this.protocol = Objects.requireNonNull(protocol, "protocol");
        this.executionRouting = Objects.requireNonNull(executionRouting);
    }

    /**
     * Optimistic preparation token, not authority to execute or to reserve a Session.
     */
    public record Candidate(DurableAgentSubmission submission, long sessionHead, long historyHead, long sessionRevision) {
        /**
         * Creates a preparation token without a Session revision fence.
         *
         * @param submission retained pending input
         * @param sessionHead observed nonnegative Session append head
         * @param historyHead selected history horizon no greater than the append head
         */
        public Candidate(DurableAgentSubmission submission, long sessionHead, long historyHead) {
            this(submission, sessionHead, historyHead, -1);
        }

        /**
         * Validates pending-input identity and its selected history horizon.
         *
         * @param submission retained pending input
         * @param sessionHead observed nonnegative Session append head
         * @param historyHead selected history horizon no greater than the append head
         * @param sessionRevision observed Session revision, or -1 when no revision fence applies
         */
        public Candidate {
            Objects.requireNonNull(submission, "submission");
            if (submission.state() != State.PENDING || sessionHead < 0 || historyHead < 0 || historyHead > sessionHead) {
                throw new IllegalArgumentException("Candidate requires pending input and a valid history horizon");
            }
        }
    }

    /**
     * Accepts only bounded queued work and never appends active Session history or allocates a Run.
     * Replays are resolved before queue capacity, current history, or expiration checks.
     *
     * @param request exact immutable input intent and queue deadline policy
     * @param maximumPending maximum pending inputs allowed for the Session, from 1 through 1,024
     * @return newly accepted or identically replayed submission; acceptance does not start execution
     */
    public DurableAgentSubmission accept(Request request, int maximumPending) {
        Objects.requireNonNull(request, "request");
        if (maximumPending < 1 || maximumPending > 1024) {
            throw new IllegalArgumentException("maximumPending must be 1..1024");
        }
        try {
            return protocol.transaction(connection -> accept(connection, request, maximumPending));
        } catch (DurableAgentProtocolException failure) {
            return protocol.resolveOriginal(failure,
                    () -> lookup(request.requestId()).map(value -> requireSame(value, request)));
        }
    }

    /**
     * Caller-owned transaction participant for atomic background handoff; never commits or closes.
     */
    DurableAgentSubmission accept(Connection connection, Request request, int maximumPending) throws SQLException {
        Objects.requireNonNull(request, "request");
        if (protocol.hasSessionAuthority()) {
            throw new IllegalStateException("Session commands require the command authority");
        }
        if (connection.getAutoCommit() || maximumPending < 1 || maximumPending > 1024) {
            throw new IllegalArgumentException("Caller transaction and bounded queue capacity are required");
        }
        protocol.lockHead(connection, request.sessionId());
        protocol.lockRequest(connection, request.requestId());
        Optional<DurableAgentSubmission> old = read(connection, request.requestId());
        if (old.isPresent()) {
            return requireSame(old.orElseThrow(), request);
        }
        if (protocol.lookup(connection, request.requestId(), request.canonicalIntent()).isPresent()) {
            throw fail(Failure.INTENT_CONFLICT, "Request identity already has a direct admission");
        }
        Instant now = now(connection);
        if (request.expiresAt() != null && !request.expiresAt().isAfter(now)
                || request.executionDeadline() != null && !request.executionDeadline().isAfter(now)) {
            throw new IllegalArgumentException("New input deadlines must be in the future");
        }
        long currentHead = protocol.head(connection, request.sessionId());
        if (request.fixedHistoryHead() != null && request.fixedHistoryHead() > currentHead) {
            throw fail(Failure.HEAD_CONFLICT, "Fixed history is not committed");
        }
        expire(connection, protocol.scope(), request.sessionId(), now);
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT count(*) FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND state IN('PENDING','QUEUED')")) {
            query.setString(1, protocol.scope());
            query.setString(2, request.sessionId());
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                if (rows.getInt(1) >= maximumPending) {
                    throw fail(Failure.QUEUE_FULL, "Session input queue is full");
                }
            }
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO cfa_durable_submission(scope_id,request_id,session_id,canonical_intent,definition_id,"
                + "request_payload,fixed_history_head,accepted_at,expires_at,execution_deadline) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
            insert.setString(1, protocol.scope());
            insert.setString(2, request.requestId());
            insert.setString(3, request.sessionId());
            insert.setBytes(4, request.canonicalIntent());
            insert.setString(5, request.definitionId());
            insert.setBytes(6, request.payload());
            insert.setObject(7, request.fixedHistoryHead());
            insert.setTimestamp(8, Timestamp.from(now));
            insert.setTimestamp(9, timestamp(request.expiresAt()));
            insert.setTimestamp(10, timestamp(request.executionDeadline()));
            insert.executeUpdate();
        }
        return read(connection, request.requestId()).orElseThrow();
    }

    /**
     * Reads the retained submission state within this scope.
     *
     * @param requestId original input identity
     * @return retained submission, or empty when unavailable
     */
    public Optional<DurableAgentSubmission> lookup(String requestId) {
        String key = text(requestId, "requestId", 160);
        return protocol.transaction(connection -> read(connection, key));
    }

    /**
     * Selects only the oldest pending input for an idle Session, retaining no locks after return.
     *
     * @param sessionId Session whose oldest eligible input is selected
     * @return optimistic preparation token, or empty when no eligible input is available
     */
    public Optional<Candidate> candidate(String sessionId) {
        String session = text(sessionId, "sessionId", 160);
        return protocol.transaction(connection -> {
            protocol.lockHead(connection, session);
            if (protocol.hasSessionAuthority() && !executionRouting.allowsSession(connection, protocol.scope(), session)) {
                return Optional.empty();
            }
            expirePending(connection, session);
            if (!idle(connection, session)) {
                return Optional.empty();
            }
            Optional<DurableAgentSubmission> first = first(connection, session);
            if (first.isEmpty()) {
                return Optional.empty();
            }
            if (protocol.hasSessionAuthority() && PostgresSessionPauses.queuedBlocked(connection,protocol.scope(),session,first.orElseThrow().request().requestId())) return Optional.empty();
            long head = protocol.head(connection, session);
            DurableAgentSubmission submission = first.orElseThrow();
            Long fixed = submission.request().fixedHistoryHead();
            long revision = -1;
            if (protocol.hasSessionAuthority()) {
                try (var query = connection.prepareStatement(
                        "SELECT revision FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?")) {
                    query.setString(1, protocol.scope());
                    query.setString(2, session);
                    try (var row = query.executeQuery()) {
                        row.next();
                        revision = row.getLong(1);
                    }
                }
            }
            return Optional.of(new Candidate(submission, head, fixed == null ? head : fixed, revision));
        });
    }

    /**
     * Commits acceptance-to-Run binding, input append and CF start in one transaction.
     * A head conflict requires fresh preparation; callers must not reuse the old continuation.
     * Withdrawal/expiration and promotion have one winner under the same Session lock.
     *
     * @param candidate pending input and snapshot identities used during preparation
     * @param prepared native Run and encoded input prepared for that exact candidate
     * @return committed binding state, or the existing decision if another outcome already won
     */
    public DurableAgentSubmission promote(Candidate candidate, PreparedAdmission prepared) {
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(prepared, "prepared");
        Request request = candidate.submission().request();
        try {
            return protocol.transaction(connection -> {
                protocol.lockHead(connection, request.sessionId());
                protocol.lockRequest(connection, request.requestId());
                DurableAgentSubmission current = requireSame(require(connection, request.requestId()), request);
                requireCandidateIdentity(candidate, current);
                if (current.state() != State.PENDING) {
                    return current;
                }
                if (protocol.hasSessionAuthority()
                        && !executionRouting.allowsSession(connection, protocol.scope(), request.sessionId())) {
                    throw new IllegalStateException(
                            "Original Session execution requirement is not supported by this worker");
                }
                expirePending(connection, request.sessionId());
                current = require(connection, request.requestId());
                if (current.state() != State.PENDING) {
                    return current;
                }
                if (first(connection, request.sessionId()).orElseThrow().sequence() != current.sequence()) {
                    throw fail(Failure.QUEUE_PENDING, "Earlier accepted input must be applied first");
                }
                protocol.requireIdle(connection, request.sessionId());
                if (protocol.head(connection, request.sessionId()) != candidate.sessionHead()) {
                    throw fail(Failure.HEAD_CONFLICT, "Session head changed during preparation");
                }
                long expectedHistory =
                        request.fixedHistoryHead() == null ? candidate.sessionHead() : request.fixedHistoryHead();
                if (candidate.historyHead() != expectedHistory) {
                    throw fail(Failure.PROTOCOL_CONFLICT, "Preparation changed the retained history policy");
                }
                if (protocol.hasSessionAuthority()) {
                    protocol.sessionAuthority().prepareBinding(connection, candidate, prepared.run().runId());
                }
                protocol.admitPrepared(connection, request.requestId(), request.canonicalIntent(),
                        Optional.of(new SessionTarget(request.sessionId(), candidate.sessionHead())), prepared);
                if (!protocol.hasSessionAuthority()) {
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE cfa_durable_submission SET state='APPLIED',run_id=?,applied_session_head=?,"
                            + "applied_history_head=?,decided_at=clock_timestamp() WHERE scope_id=? AND request_id=? AND state IN('PENDING','QUEUED')")) {
                        update.setObject(1, UUID.fromString(prepared.run().runId().value()));
                        update.setLong(2, candidate.sessionHead());
                        update.setLong(3, candidate.historyHead());
                        update.setString(4, protocol.scope());
                        update.setString(5, request.requestId());
                        if (update.executeUpdate() != 1) {
                            throw fail(Failure.PROTOCOL_CONFLICT, "Input lost its application decision");
                        }
                    }
                }
                return require(connection, request.requestId());
            });
        } catch (DurableAgentProtocolException failure) {
            return protocol.resolveOriginal(failure, () -> lookup(request.requestId())
                    .map(value -> requireSame(value, request))
                    .filter(value -> value.state() != State.PENDING));
        }
    }

    /**
     * Withdraws still-pending input without cancelling a Run that already won admission.
     *
     * @param requestId retained input identity
     * @param canonicalIntent exact original request bytes used to verify identity
     * @return winning retained submission decision
     */
    public DurableAgentSubmission withdraw(String requestId, byte[] canonicalIntent) {
        return decide(requestId, canonicalIntent, State.WITHDRAWN, "withdrawn");
    }

    /**
     * Permanently rejects an invalid retained input; infrastructure failures must remain pending.
     *
     * @param requestId retained input identity
     * @param canonicalIntent exact original request bytes used to verify identity
     * @param reason nonblank permanent rejection explanation of at most 256 characters
     * @return winning retained submission decision
     */
    public DurableAgentSubmission reject(String requestId, byte[] canonicalIntent, String reason) {
        return decide(requestId, canonicalIntent, State.REJECTED, text(reason, "reason", 256));
    }

    /**
     * Rebuildable discovery position for one Session with pending input.
     *
     * @param sessionId Session containing pending input in this scope
     * @param firstSequence earliest pending discovery sequence used as the traversal cursor
     */
    public record PendingSession(String sessionId, long firstSequence) {}

    /**
     * Bounded, rebuildable discovery; it grants neither an execution lease nor a Session reservation.
     *
     * @param limit maximum Sessions returned, from 1 through 256
     * @return Session identities in pending discovery order
     */
    public List<String> pendingSessions(int limit) {
        return pendingSessionsAfter(0, limit).stream().map(PendingSession::sessionId).toList();
    }

    /**
     * Stable traversal for fair bounded sweeps; reset the cursor to zero after reaching the end.
     *
     * @param afterSequence exclusive nonnegative discovery cursor
     * @param limit maximum Sessions returned, from 1 through 256
     * @return pending Session identities and their discovery positions
     */
    public List<PendingSession> pendingSessionsAfter(long afterSequence, int limit) {
        return pendingSessionsInCycle(afterSequence, Long.MAX_VALUE, limit);
    }

    long beginPendingCycle() {
        return protocol.transaction(connection -> {
            try (var query = connection.prepareStatement(
                    "SELECT COALESCE(max(" + discoveryColumn()
                    + "),0) FROM cfa_durable_submission WHERE scope_id=? AND state IN('PENDING','QUEUED')")) {
                query.setString(1, protocol.scope());
                try (var rows = query.executeQuery()) {
                    rows.next();
                    return rows.getLong(1);
                }
            }
        });
    }

    List<PendingSession> pendingSessionsInCycle(long afterSequence, long throughSequence, int limit) {
        if (afterSequence < 0 || limit < 1 || limit > 256) {
            throw new IllegalArgumentException("Discovery limit must be 1..256");
        }
        return protocol.transaction(connection -> {
            List<PendingSession> sessions = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT s.session_id,min(s." + discoveryColumn()
                    + ") FROM cfa_durable_submission s WHERE s.scope_id=? AND s.state IN('PENDING','QUEUED') "
                    + "AND s." + discoveryColumn() + "<=? "
                    + (protocol.hasSessionAuthority()
                    // Expiry is independent of promotion. candidate() rechecks both under the Session lock.
                    ? "AND " + executionRouting.sessionPredicate("s.scope_id", "s.session_id")
                        + " AND (s.expires_at <= CURRENT_TIMESTAMP OR "
                    : "AND (") + "NOT EXISTS (SELECT 1 FROM cfa_durable_admission a WHERE a.scope_id=s.scope_id "
                    + "AND a.session_id=s.session_id AND " + (protocol.hasSessionAuthority()
                    ? "a.publication_released_at" : "a.released_at") + " IS NULL)) GROUP BY s.session_id "
                    + "HAVING min(s." + discoveryColumn() + ")>? ORDER BY min(s." + discoveryColumn() + ") LIMIT ?")) {
                query.setString(1, protocol.scope());
                query.setLong(2, throughSequence);
                int parameter = protocol.hasSessionAuthority() ? executionRouting.bind(query, 3) : 3;
                query.setLong(parameter++, afterSequence);
                query.setInt(parameter, limit);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        sessions.add(new PendingSession(rows.getString(1), rows.getLong(2)));
                    }
                }
            }
            return List.copyOf(sessions);
        });
    }

    private DurableAgentSubmission decide(String requestId, byte[] canonicalIntent, State state, String reason) {
        if (protocol.hasSessionAuthority()) {
            throw new SessionAuthorityException(
                    SessionAuthorityException.Reason.INTEGRITY_FAILURE);
        }
        String key = text(requestId, "requestId", 160);
        byte[] intent = bytes(canonicalIntent, "canonicalIntent");
        DurableAgentSubmission known =
                lookup(key).orElseThrow(() -> fail(Failure.NOT_FOUND, "Input is unavailable in this scope"));
        try {
            return protocol.transaction(connection -> {
                protocol.lockHead(connection, known.request().sessionId());
                protocol.lockRequest(connection, key);
                DurableAgentSubmission current = require(connection, key);
                if (!Arrays.equals(intent, current.request().canonicalIntent())) {
                    throw fail(Failure.INTENT_CONFLICT, "Input identity has different intent");
                }
                if (current.state() == State.PENDING) {
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE cfa_durable_submission SET state=?,decided_at=clock_timestamp(),rejection_reason=? "
                            + "WHERE scope_id=? AND request_id=? AND state IN('PENDING','QUEUED')")) {
                        update.setString(1, state.name());
                        update.setString(2, reason);
                        update.setString(3, protocol.scope());
                        update.setString(4, key);
                        update.executeUpdate();
                    }
                }
                return require(connection, key);
            });
        } catch (DurableAgentProtocolException failure) {
            if (failure.failure() == Failure.STORE_UNAVAILABLE) {
                DurableAgentSubmission committed = lookup(key).orElseThrow(() -> failure);
                if (!Arrays.equals(intent, committed.request().canonicalIntent())) {
                    throw fail(Failure.INTENT_CONFLICT, "Input identity has different intent");
                }
                if (committed.state() != State.PENDING) {
                    return committed;
                }
            }
            throw failure;
        }
    }

    private boolean idle(Connection connection, String sessionId) throws SQLException {
        try {
            protocol.requireIdle(connection, sessionId);
            return true;
        } catch (DurableAgentProtocolException busy) {
            if (busy.failure() != Failure.SESSION_BUSY) {
                throw busy;
            }
            return false;
        }
    }

    private Optional<DurableAgentSubmission> first(Connection connection, String sessionId) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND state IN('PENDING','QUEUED') "
                + "ORDER BY queue_sequence LIMIT 1")) {
            query.setString(1, protocol.scope());
            query.setString(2, sessionId);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? Optional.of(submission(rows)) : Optional.empty();
            }
        }
    }

    static void expire(Connection connection, String scope, String sessionId) throws SQLException {
        expire(connection, scope, sessionId, now(connection));
    }

    private static void expire(Connection connection, String scope, String sessionId, Instant now) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE cfa_durable_submission SET state='EXPIRED',decided_at=?,rejection_reason='deadline elapsed' "
                + "WHERE scope_id=? AND session_id=? AND state='PENDING' AND (expires_at<=? OR execution_deadline<=?)")) {
            update.setTimestamp(1, Timestamp.from(now));
            update.setString(2, scope);
            update.setString(3, sessionId);
            update.setTimestamp(4, Timestamp.from(now));
            update.setTimestamp(5, Timestamp.from(now));
            update.executeUpdate();
        }
    }

    private DurableAgentSubmission require(Connection connection, String key) throws SQLException {
        return read(connection, key).orElseThrow(() -> fail(Failure.NOT_FOUND, "Input is unavailable in this scope"));
    }

    private Optional<DurableAgentSubmission> read(Connection connection, String key) throws SQLException {
        try (PreparedStatement query =
                connection.prepareStatement("SELECT * FROM cfa_durable_submission WHERE scope_id=? AND request_id=?")) {
            query.setString(1, protocol.scope());
            query.setString(2, key);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? Optional.of(submission(rows)) : Optional.empty();
            }
        }
    }

    private DurableAgentSubmission submission(ResultSet row) throws SQLException {
        Request request = new Request(row.getString("request_id"), row.getBytes("canonical_intent"),
                row.getString("session_id"), (Long) row.getObject("fixed_history_head"), row.getString("definition_id"),
                row.getBytes("request_payload"), instant(row.getTimestamp("expires_at")),
                instant(row.getTimestamp("execution_deadline")));
        UUID run = row.getObject("run_id", UUID.class);
        Timestamp decided = row.getTimestamp("decided_at");
        return new DurableAgentSubmission(protocol.scope(), request, row.getLong("queue_sequence"),
                row.getTimestamp("accepted_at").toInstant(),
                switch (row.getString("state")) {
                    case "QUEUED" -> State.PENDING;
                    case "BOUND" -> State.APPLIED;
                    case "TERMINAL" -> State.WITHDRAWN;
                    default -> State.valueOf(row.getString("state"));
                }, run == null ? null : new ProcessRunId(run.toString()), (Long) row.getObject("applied_session_head"),
                (Long) row.getObject("applied_history_head"), decided == null ? null : decided.toInstant(),
                row.getString("rejection_reason"));
    }

    private static DurableAgentSubmission requireSame(DurableAgentSubmission old, Request request) {
        Request accepted = old.request();
        if (!accepted.requestId().equals(request.requestId())
                || !Arrays.equals(accepted.canonicalIntent(), request.canonicalIntent())
                || !accepted.sessionId().equals(request.sessionId())
                || !Objects.equals(accepted.fixedHistoryHead(), request.fixedHistoryHead())
                || !accepted.definitionId().equals(request.definitionId())
                || !Arrays.equals(accepted.payload(), request.payload())
                || !Objects.equals(accepted.expiresAt(), request.expiresAt())
                || !Objects.equals(accepted.executionDeadline(), request.executionDeadline())) {
            throw fail(Failure.INTENT_CONFLICT, "Input identity has different accepted semantics");
        }
        return old;
    }

    private void requireCandidateIdentity(Candidate candidate, DurableAgentSubmission current) {
        if (!candidate.submission().scope().equals(protocol.scope())
                || candidate.submission().sequence() != current.sequence()) {
            throw fail(Failure.PROTOCOL_CONFLICT, "Candidate belongs to a different acceptance");
        }
    }

    private String discoveryColumn() {
        return protocol.hasSessionAuthority() ? "discovery_sequence" : "queue_sequence";
    }

    private void expirePending(Connection connection, String session) throws SQLException {
        if (protocol.hasSessionAuthority()) {
            protocol.sessionAuthority().expire(connection, session);
        } else {
            expire(connection, protocol.scope(), session, now(connection));
        }
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static Instant now(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT clock_timestamp()")) {
            rows.next();
            return rows.getTimestamp(1).toInstant();
        }
    }

    private static DurableAgentProtocolException fail(Failure failure, String message) {
        return new DurableAgentProtocolException(failure, message);
    }

    private static String text(String value, String name, int maximum) {
        if (value == null || value.isBlank() || value.length() > maximum) {
            throw new IllegalArgumentException(name + " must be bounded text");
        }
        return value;
    }

    private static byte[] bytes(byte[] value, String name) {
        Objects.requireNonNull(value, name);
        if (value.length < 1 || value.length > 1048576) {
            throw new IllegalArgumentException(name + " must contain 1..1048576 bytes");
        }
        return value.clone();
    }
}
