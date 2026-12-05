package io.github.ohyusu.longo.durable.postgres;

import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.admission.DurableAgentBackgroundJob;
import io.github.ohyusu.longo.durable.admission.DurableAgentNotification;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Detached, explicitly budgeted Agent work with durable notification-only delivery. The stable
 * logical call returns one jobRef even if its ACK is lost. Parent completion/cancellation never
 * cancels an accepted child. Callers must separately authorize the child's capabilities, budget
 * and resource ownership; no parent budget or workspace permission is silently inherited.
 *
 * <p>A notification contains provenance and a queryable result reference, not a new USER prompt.
 * Product clients can display it immediately and request explanation through normal queued input.
 * Delivery does not claim user visibility; acknowledgement is an explicit separate operation.</p>
 */
public final class PostgresDurableAgentBackground {
    private static final JsonMapper JSON = JsonMapper
        .builder()
        .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();
    private final PostgresDurableAgentApplication application;
    private final PostgresDurableAgentProtocol protocol;
    private long deliveryCursor;
    private long deliveryUpperBound;

    private record DeliveryCandidate(RunId runId, long acceptedSequence) {}

    PostgresDurableAgentBackground(PostgresDurableAgentApplication application, PostgresDurableAgentProtocol protocol) {
        this.application = application;
        this.protocol = protocol;
    }

    /**
     * Returns only after native child admission and handoff provenance share a committed transaction.
     *
     * @param parentRunId admitted parent Run in this authenticated scope
     * @param logicalCallId stable call identity within the parent, reused only for identical intent
     * @param child explicitly authorized detached command with no foreground Session binding
     * @param targetSessionId Session receiving notification provenance rather than an automatic USER input
     * @return retained child admission and handoff identity, including on an identical replay
     */
    public DurableAgentBackgroundJob start(RunId parentRunId, String logicalCallId, DurableAgentCommand child,
            String targetSessionId) {
        application.requireOpen();
        Objects.requireNonNull(parentRunId, "parentRunId");
        logicalCallId = text(logicalCallId, "logicalCallId", 256);
        targetSessionId = text(targetSessionId, "targetSessionId", 160);
        if (Objects.requireNonNull(child, "child").sessionId() != null) {
            throw new IllegalArgumentException("Detached child must not own the foreground Session writer");
        }
        protocol.requireRun(new ProcessRunId(parentRunId.value()));
        String key = digest(parentRunId.value() + '\n' + logicalCallId);
        byte[] intent = JSON.writeValueAsBytes(Map.of("parent", parentRunId.value(), "call", logicalCallId, "target",
                targetSessionId, "child", JSON.readTree(child.encode()), "lifecycle", "DETACHED", "delivery",
                "NOTIFY_ONLY"));
        if (intent.length > 1_048_576) {
            throw new IllegalArgumentException("Background intent exceeds 1 MiB");
        }
        var previous = lookupKey(key, intent);
        if (previous.isPresent()) {
            return previous.orElseThrow();
        }
        var prepared = application.prepare(child, 0);
        String call = logicalCallId;
        String target = targetSessionId;
        try {
            return protocol.transaction(connection -> {
                protocol.lockRequest(connection, "background-parent:" + parentRunId.value());
                protocol.lockRequest(connection, "background:" + key);
                Optional<DurableAgentBackgroundJob> old = readKey(connection, key, intent);
                if (old.isPresent()) {
                    return old.orElseThrow();
                }
                try (var bounds = connection.prepareStatement(
                        "SELECT (SELECT count(*) FROM cfa_durable_background WHERE scope_id=? AND parent_run_id=?),"
                        + " (SELECT count(*) FROM cfa_durable_background WHERE scope_id=? AND child_run_id=?)")) {
                    bounds.setString(1, protocol.scope());
                    bounds.setObject(2, UUID.fromString(parentRunId.value()));
                    bounds.setString(3, protocol.scope());
                    bounds.setObject(4, UUID.fromString(parentRunId.value()));
                    try (var rows = bounds.executeQuery()) {
                        rows.next();
                        if (rows.getLong(1) >= 16 || rows.getLong(2) != 0) {
                            throw new IllegalArgumentException(
                                    "Background work permits at most 16 children and no recursive delegation");
                        }
                    }
                }
                // The admission namespace is shared with ordinary input: an unrelated use is a conflict.
                if (protocol.lookup(connection, "background:" + key, intent).isPresent()) {
                    throw conflict("Background identity has no matching handoff");
                }
                try (var queued =
                        connection.prepareStatement(
                                "SELECT 1 FROM cfa_durable_submission WHERE scope_id=? AND request_id=?")) {
                    queued.setString(1, protocol.scope());
                    queued.setString(2, "background:" + key);
                    try (var rows = queued.executeQuery()) {
                        if (rows.next()) {
                            throw conflict("Background identity belongs to queued input");
                        }
                    }
                }
                protocol.admitPrepared(connection, "background:" + key, intent, Optional.empty(), prepared);
                try (var insert = connection.prepareStatement(
                        "INSERT INTO cfa_durable_background"
                        + "(scope_id,job_key,parent_run_id,logical_call_id,child_run_id,target_session_id,canonical_intent)"
                        + " VALUES (?,?,?,?,?,?,?)")) {
                    insert.setString(1, protocol.scope());
                    insert.setString(2, key);
                    insert.setObject(3, UUID.fromString(parentRunId.value()));
                    insert.setString(4, call);
                    insert.setObject(5, UUID.fromString(prepared.run().runId().value()));
                    insert.setString(6, target);
                    insert.setBytes(7, intent);
                    insert.executeUpdate();
                }
                return readKey(connection, key, intent).orElseThrow();
            });
        } catch (DurableAgentProtocolException failure) {
            return protocol.resolveOriginal(failure, () -> lookupKey(key, intent));
        }
    }

    /**
     * Reads retained handoff provenance within this scope.
     *
     * @param jobRef child Run identity returned by background admission
     * @return matching background job, or a scope-local not-found failure
     */
    public DurableAgentBackgroundJob job(RunId jobRef) {
        return protocol.transaction(connection -> {
            try (var query =
                    connection.prepareStatement(
                            "SELECT * FROM cfa_durable_background WHERE scope_id=? AND child_run_id=?")) {
                query.setString(1, protocol.scope());
                query.setObject(2, UUID.fromString(jobRef.value()));
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) {
                        throw missing();
                    }
                    return job(rows);
                }
            }
        });
    }

    /**
     * Reads the authoritative child result after checking its scope-owned handoff.
     *
     * @param jobRef child Run identity returned by background admission
     * @return current result classification; terminal completion alone does not imply business success
     */
    public DurableAgentResult result(RunId jobRef) {
        job(jobRef);
        return application.agents().result(jobRef);
    }

    /**
     * Delivers committed results regardless of whether the foreground Session is currently busy.
     * Each disposable scan has a fixed finite horizon, so new arrivals cannot indefinitely
     * postpone retrying an earlier unreadable result.
     *
     * @param limit maximum candidates examined in this delivery pass, from 1 through 256
     * @return number of notifications newly committed by this pass
     */
    public synchronized int deliver(int limit) {
        bounded(limit);
        if (deliveryCursor >= deliveryUpperBound) {
            restartDeliveryScan();
        }
        List<DeliveryCandidate> ready = pendingDelivery(deliveryCursor, deliveryUpperBound, limit);
        if (ready.isEmpty() && deliveryUpperBound != 0) {
            restartDeliveryScan();
            ready = pendingDelivery(0, deliveryUpperBound, limit);
        }
        int count = 0;
        RuntimeException failure = null;
        for (DeliveryCandidate candidate : ready) {
            deliveryCursor = candidate.acceptedSequence();
            RunId run = candidate.runId();
            try {
                var result = application.agents().result(run);
                String kind = result instanceof DurableAgentResult.Completed
                        ? "COMPLETED"
                        : result instanceof DurableAgentResult.Cancelled
                        ? "CANCELLED"
                        : result instanceof DurableAgentResult.ProcessFailed ? "PROCESS_FAILED" : null;
                if (kind == null) {
                    continue;
                }
                String agentTermination =
                        result instanceof DurableAgentResult.Completed completed ? completed
                    .result()
                    .termination()
                    .name() : null;
                // Native terminal identity cannot be replaced; full source retention remains in force.
                String identity = digest(
                        "compileflow-agent.background-result/v1\n" + run.value() + '\n' + kind + '\n'
                        + (agentTermination == null ? "" : agentTermination));
                String target = job(run).targetSessionId();
                count += protocol.transaction(connection -> {
                    // Serialize delivery commits for this target so a reader cursor cannot skip a late commit.
                    protocol.lockRequest(connection, "notification:" + target);
                    try (var update = connection.prepareStatement(
                            "UPDATE cfa_durable_background SET result_identity=?,"
                            + "terminal_kind=?,agent_termination=?,delivered_at=clock_timestamp(),"
                            + "notification_sequence=nextval('cfa_durable_background_delivery_seq') "
                            + "WHERE scope_id=? AND child_run_id=? AND delivered_at IS NULL")) {
                        update.setString(1, identity);
                        update.setString(2, kind);
                        update.setString(3, agentTermination);
                        update.setString(4, protocol.scope());
                        update.setObject(5, UUID.fromString(run.value()));
                        return update.executeUpdate();
                    }
                });
            } catch (RuntimeException problem) {
                if (failure == null) {
                    failure = problem;
                } else if (failure != problem) {
                    failure.addSuppressed(problem);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        return count;
    }

    private void restartDeliveryScan() {
        long highWater = protocol.transaction(connection -> {
            try (var query = connection.prepareStatement(
                    "SELECT coalesce(max(b.accepted_sequence),0) FROM cfa_durable_background b "
                    + "JOIN public.cf_durable_run r ON r.run_id=b.child_run_id WHERE b.scope_id=? "
                    + "AND b.delivered_at IS NULL AND r.status IN ('SUCCEEDED','FAILED','CANCELLED')")) {
                query.setString(1, protocol.scope());
                try (var rows = query.executeQuery()) {
                    rows.next();
                    return rows.getLong(1);
                }
            }
        });
        deliveryCursor = 0;
        deliveryUpperBound = highWater;
    }

    private List<DeliveryCandidate> pendingDelivery(long afterSequence, long throughSequence, int limit) {
        return protocol.transaction(connection -> {
            List<DeliveryCandidate> found = new ArrayList<>();
            try (var query = connection.prepareStatement(
                    "SELECT b.child_run_id,b.accepted_sequence FROM cfa_durable_background b"
                    + " JOIN public.cf_durable_run r ON r.run_id=b.child_run_id WHERE b.scope_id=?"
                    + " AND b.delivered_at IS NULL AND r.status IN ('SUCCEEDED','FAILED','CANCELLED')"
                    + " AND b.accepted_sequence>? AND b.accepted_sequence<=? ORDER BY b.accepted_sequence LIMIT ?")) {
                query.setString(1, protocol.scope());
                query.setLong(2, afterSequence);
                query.setLong(3, throughSequence);
                query.setInt(4, limit);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        found.add(new DeliveryCandidate(RunId.of(rows.getString(1)), rows.getLong(2)));
                    }
                }
            }
            return found;
        });
    }

    /**
     * Reads delivered notifications in ascending sequence, including acknowledged entries.
     *
     * @param sessionId target Session in this authenticated scope
     * @param afterSequence exclusive nonnegative notification cursor
     * @param limit maximum returned notifications, from 1 through 256
     * @return immutable page of delivered result references and acknowledgement state
     */
    public List<DurableAgentNotification> notifications(String sessionId, long afterSequence, int limit) {
        text(sessionId, "sessionId", 160);
        bounded(limit);
        if (afterSequence < 0) {
            throw new IllegalArgumentException("afterSequence must be nonnegative");
        }
        return protocol.transaction(connection -> {
            List<DurableAgentNotification> result = new ArrayList<>();
            try (var query = connection.prepareStatement(
                    "SELECT child_run_id,parent_run_id,logical_call_id,target_session_id,created_at,"
                    + "result_identity,terminal_kind,agent_termination,delivered_at,"
                    + "notification_sequence,acknowledged_at FROM cfa_durable_background WHERE scope_id=?"
                    + " AND target_session_id=? AND delivered_at IS NOT NULL AND notification_sequence>?"
                    + " ORDER BY notification_sequence LIMIT ?")) {
                query.setString(1, protocol.scope());
                query.setString(2, sessionId);
                query.setLong(3, afterSequence);
                query.setInt(4, limit);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) {
                        var ack = rows.getTimestamp("acknowledged_at");
                        result.add(
                                new DurableAgentNotification(rows.getLong("notification_sequence"), job(rows),
                                        rows.getString("result_identity"), rows.getString("terminal_kind"),
                                        rows.getString("agent_termination"),
                                        rows.getTimestamp("delivered_at").toInstant(),
                                        ack == null ? null : ack.toInstant()));
                    }
                }
            }
            return List.copyOf(result);
        });
    }

    /**
     * Idempotently records explicit acknowledgement of an already delivered notification.
     *
     * @param jobRef child Run whose notification the caller acknowledges
     */
    public void acknowledge(RunId jobRef) {
        job(jobRef);
        protocol.transaction(connection -> {
            try (var query = connection.prepareStatement(
                    "SELECT delivered_at FROM cfa_durable_background WHERE scope_id=? AND child_run_id=?")) {
                query.setString(1, protocol.scope());
                query.setObject(2, UUID.fromString(jobRef.value()));
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) {
                        throw missing();
                    }
                    if (rows.getTimestamp(1) == null) {
                        throw new DurableAgentProtocolException(DurableAgentProtocolException.Failure.PROTOCOL_CONFLICT,
                                "Notification has not been delivered");
                    }
                }
            }
            try (var update = connection.prepareStatement(
                    "UPDATE cfa_durable_background SET acknowledged_at=clock_timestamp()"
                    + " WHERE scope_id=? AND child_run_id=? AND delivered_at IS NOT NULL AND acknowledged_at IS NULL")) {
                update.setString(1, protocol.scope());
                update.setObject(2, UUID.fromString(jobRef.value()));
                update.executeUpdate();
            }
            return null;
        });
    }

    private Optional<DurableAgentBackgroundJob> lookupKey(String key, byte[] intent) {
        return protocol.transaction(connection -> readKey(connection, key, intent));
    }

    private Optional<DurableAgentBackgroundJob> readKey(Connection connection, String key, byte[] intent)
            throws SQLException {
        try (var query =
                connection.prepareStatement("SELECT * FROM cfa_durable_background WHERE scope_id=? AND job_key=?")) {
            query.setString(1, protocol.scope());
            query.setString(2, key);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                if (!Arrays.equals(intent, rows.getBytes("canonical_intent"))) {
                    throw conflict("Logical background call was reused with different intent");
                }
                return Optional.of(job(rows));
            }
        }
    }

    private static DurableAgentBackgroundJob job(ResultSet row) throws SQLException {
        return new DurableAgentBackgroundJob(RunId.of(row.getString("child_run_id")),
                RunId.of(row.getString("parent_run_id")), row.getString("logical_call_id"),
                row.getString("target_session_id"), row.getTimestamp("created_at").toInstant());
    }

    private static String digest(String value) {
        return EvidenceDigests.sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void bounded(int limit) {
        if (limit < 1 || limit > 256) {
            throw new IllegalArgumentException("limit must be 1..256");
        }
    }

    private static DurableAgentProtocolException conflict(String message) {
        return new DurableAgentProtocolException(DurableAgentProtocolException.Failure.INTENT_CONFLICT, message);
    }

    private static DurableAgentProtocolException missing() {
        return new DurableAgentProtocolException(DurableAgentProtocolException.Failure.NOT_FOUND,
                "Background job is unavailable in this scope");
    }

    private static String text(String value, String name, int maximum) {
        if (Objects.requireNonNull(value, name).isBlank() || value.length() > maximum) {
            throw new IllegalArgumentException(name + " must be nonblank and bounded");
        }
        return value;
    }
}
