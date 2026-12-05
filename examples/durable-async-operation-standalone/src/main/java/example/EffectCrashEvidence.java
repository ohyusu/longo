package example;

import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import example.OperationProtocol.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import javax.sql.DataSource;

/** Bounded, read-only CF inspection plus application-owned fault-probe observations. */
final class EffectCrashEvidence {
    private final DataSource source;
    EffectCrashEvidence(DataSource source) { this.source = source; }

    void action(String point, String element, EffectInvocation invocation, Object value) {
        NativeEffect effect = effect(invocation.runId(), element);
        require(effect.effectId().equals(invocation.effectId()), "Invocation and native Effect differ");
        write(invocation.runId(), invocation.effectId(), element, point, invocation.dispatchAttemptNo(),
                invocation.leaseTokenFingerprint(), value == null ? null : valueDigest(value), effect.inputDigest(),
                effect.resultDigest(), invocation.claimAuthorityTime(), invocation.leaseUntilAtClaim(), null);
    }

    void claim(String point, DurableStore.EffectClaim claim, Object value, byte[] result) {
        write(claim.runId().value(), claim.lease().effectId().toString(), claim.elementId(), point,
                claim.dispatchAttempts(), bytesDigest(claim.lease().token().toString().getBytes(StandardCharsets.UTF_8)),
                value == null ? null : valueDigest(value), bytesDigest(claim.input().payload()),
                result == null ? null : bytesDigest(result), claim.authorityTime(), claim.leaseUntil(), claim.unknownSince());
    }

    private void write(String runId, String effectId, String element, String point, int attempt,
            String tokenFingerprint, String valueDigest, String inputDigest, String resultDigest,
            Instant authorityTime, Instant leaseUntil, Instant unknownSince) {
        sql(connection -> {
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO async_example.effect_crash_probe
                    (run_id,effect_id,element_id,point,dispatch_attempt,jvm_pid,token_fingerprint,
                     value_digest,input_digest,result_digest,authority_time,lease_until,unknown_since)
                    VALUES (?::uuid,?::uuid,?,?,?,?,?,?,?,?,?,?,?)
                    """)) {
                insert.setQueryTimeout(10);
                insert.setString(1, runId); insert.setString(2, effectId); insert.setString(3, element);
                insert.setString(4, point); insert.setInt(5, attempt); insert.setLong(6, ProcessHandle.current().pid());
                insert.setString(7, tokenFingerprint); insert.setString(8, valueDigest); insert.setString(9, inputDigest);
                insert.setString(10, resultDigest); insert.setTimestamp(11, Timestamp.from(authorityTime));
                insert.setTimestamp(12, Timestamp.from(leaseUntil));
                insert.setTimestamp(13, unknownSince == null ? null : Timestamp.from(unknownSince));
                require(insert.executeUpdate() == 1, "Probe observation was not committed");
            }
            return null;
        });
    }

    NativeEffect effect(String runId, String element) {
        return sql(connection -> {
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT effect_id,status,dispatch_attempts,reconcile_attempts,input_envelope,result_envelope,
                           recovery_mode,max_attempts,retry_delay_ms,recovery_deadline_ms,review_reason
                      FROM public.cf_durable_effect WHERE run_id=?::uuid AND element_id=?
                    """)) {
                query.setQueryTimeout(10); query.setString(1, runId); query.setString(2, element);
                try (ResultSet rows = query.executeQuery()) {
                    require(rows.next(), "Original native Effect is absent");
                    NativeEffect value = new NativeEffect(rows.getString(1), rows.getString(2), rows.getInt(3),
                            rows.getInt(4), bytesDigest(rows.getBytes(5)), nullableDigest(rows.getBytes(6)),
                            rows.getString(7), rows.getInt(8), rows.getLong(9), rows.getLong(10), rows.getString(11));
                    require(!rows.next(), "A second native Effect replaced the original occurrence");
                    require(value.recoveryMode().equals("RETRY") && value.maxAttempts() == 3
                            && value.delayMillis() == 100 && value.recoveryMillis() == 30000,
                            "Original frozen recovery policy was changed");
                    return value;
                }
            }
        });
    }

    List<Attempt> attempts(String runId, String effectId) {
        return sql(connection -> {
            List<Attempt> result = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT attempt_token,operation,input_digest,started_at,result_envelope,result_receipt,
                           conflicting_result,not_executed_at
                      FROM public.cf_durable_effect_attempt WHERE run_id=?::uuid AND effect_id=?::uuid
                     ORDER BY issued_at,attempt_token
                    """)) {
                query.setQueryTimeout(10); query.setString(1, runId); query.setString(2, effectId);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) result.add(new Attempt(
                            bytesDigest(rows.getString(1).getBytes(StandardCharsets.UTF_8)), rows.getString(2),
                            rows.getString(3), rows.getTimestamp(4) != null, nullableDigest(rows.getBytes(5)),
                            rows.getString(6), rows.getBytes(7) != null, rows.getTimestamp(8) != null));
                }
            }
            return List.copyOf(result);
        });
    }

    List<Event> events(String runId, String element, String point) {
        return sql(connection -> {
            List<Event> result = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT effect_id,dispatch_attempt,jvm_pid,token_fingerprint,value_digest,input_digest,
                           result_digest,authority_time,lease_until,unknown_since,observed_at
                      FROM async_example.effect_crash_probe WHERE run_id=?::uuid AND element_id=? AND point=?
                     ORDER BY dispatch_attempt
                    """)) {
                query.setQueryTimeout(10); query.setString(1, runId); query.setString(2, element); query.setString(3, point);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) result.add(new Event(rows.getString(1), rows.getInt(2), rows.getLong(3),
                            rows.getString(4), rows.getString(5), rows.getString(6), rows.getString(7),
                            instant(rows, 8), instant(rows, 9), instant(rows, 10), instant(rows, 11)));
                }
            }
            return List.copyOf(result);
        });
    }

    Optional<WaitFact> waitFact(String runId) {
        return sql(connection -> {
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT w.wait_id,w.token_digest,o.event_id,w.resolution_kind,w.due_at,w.resolved_at
                      FROM public.cf_durable_wait w LEFT JOIN public.cf_durable_outbox o
                        ON o.run_id=w.run_id AND o.occurrence_id=w.wait_id AND o.event_type='WAIT_COMMITTED'
                     WHERE w.run_id=?::uuid AND w.kind='EXTERNAL'
                    """)) {
                query.setQueryTimeout(10); query.setString(1, runId);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) return Optional.empty();
                    WaitFact result = new WaitFact(rows.getString(1), rows.getString(2), rows.getString(3),
                            rows.getString(4), instant(rows, 5), instant(rows, 6));
                    require(!rows.next(), "Another Wait or notification replaced the original occurrence");
                    return Optional.of(result);
                }
            }
        });
    }

    Map<String, Long> journal(String runId) {
        return sql(connection -> {
            Map<String, Long> result = new TreeMap<>();
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT fact_type,count(*) FROM public.cf_durable_journal
                     WHERE run_id=?::uuid GROUP BY fact_type ORDER BY fact_type
                    """)) {
                query.setQueryTimeout(10); query.setString(1, runId);
                try (ResultSet rows = query.executeQuery()) { while (rows.next()) result.put(rows.getString(1), rows.getLong(2)); }
            }
            return result;
        });
    }

    static String valueDigest(Object value) {
        if (value instanceof Prepared prepared) return OperationProtocol.hash("probe-prepared/v1",
                prepared.request().requestDigest(), prepared.prepareEffectId(), prepared.operationId());
        if (value instanceof Outcome outcome) return OperationProtocol.hash("probe-outcome/v1", outcome.operationId(),
                outcome.requestDigest(), outcome.waitOutcome().name(), outcome.receiptDigest(), outcome.result());
        throw new IllegalArgumentException("Unsupported probe value");
    }
    private static String nullableDigest(byte[] value) { return value == null ? null : bytesDigest(value); }
    private static String bytesDigest(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static Instant instant(ResultSet rows, int column) throws SQLException {
        OffsetDateTime timestamp = rows.getObject(column, OffsetDateTime.class);
        return timestamp == null ? null : timestamp.toInstant();
    }
    static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private <T> T sql(SqlWork<T> operation) {
        try (Connection connection = source.getConnection()) { return operation.run(connection); }
        catch (SQLException failure) { throw new IllegalStateException("Crash probe database operation failed", failure); }
    }
    @FunctionalInterface private interface SqlWork<T> { T run(Connection connection) throws SQLException; }

    record NativeEffect(String effectId, String status, int dispatchAttempts, int reconcileAttempts,
            String inputDigest, String resultDigest, String recoveryMode, int maxAttempts,
            long delayMillis, long recoveryMillis, String reviewReason) {}
    record Attempt(String tokenFingerprint, String operation, String inputDigest, boolean started,
            String resultDigest, String receipt, boolean conflictingResult, boolean notExecuted) {}
    record Event(String effectId, int attempt, long pid, String tokenFingerprint, String valueDigest,
            String inputDigest, String resultDigest, Instant authorityTime, Instant leaseUntil,
            Instant unknownSince, Instant observedAt) {}
    record WaitFact(String waitId, String tokenDigest, String eventId, String resolution,
            Instant dueAt, Instant resolvedAt) {}

    static String json(Object value) {
        if (value == null) return "null";
        if (value instanceof String || value instanceof Instant) {
            StringBuilder quoted = new StringBuilder("\"");
            for (char c : value.toString().toCharArray()) {
                if (c == '\\' || c == '"') quoted.append('\\').append(c);
                else if (c < 0x20) quoted.append(String.format("\\u%04x", (int) c));
                else quoted.append(c);
            }
            return quoted.append('"').toString();
        }
        if (value instanceof Boolean || value instanceof Number) return value.toString();
        if (value instanceof Map<?, ?> map) return map.entrySet().stream()
                .map(entry -> json(entry.getKey()) + ":" + json(entry.getValue()))
                .collect(java.util.stream.Collectors.joining(",", "{", "}"));
        if (value instanceof Collection<?> collection) return collection.stream().map(EffectCrashEvidence::json)
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        if (value.getClass().isRecord()) {
            Map<String, Object> fields = new LinkedHashMap<>();
            for (var component : value.getClass().getRecordComponents()) {
                try { fields.put(component.getName(), component.getAccessor().invoke(value)); }
                catch (ReflectiveOperationException impossible) { throw new AssertionError(impossible); }
            }
            return json(fields);
        }
        throw new IllegalArgumentException("Unsupported evidence value");
    }
}
