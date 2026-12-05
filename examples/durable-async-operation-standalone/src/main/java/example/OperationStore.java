package example;

import com.alibaba.compileflow.durable.api.DurableProcessEngine;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;
import example.OperationProtocol.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.*;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.sql.DataSource;

/**
 * Small application-owned business ledger. Its ACCEPTED row models an external service's
 * durable acceptance, not successful execution. Scheduling belongs entirely to native CF.
 * Production adapters replace this local service fixture with the actual domain authority.
 */
public final class OperationStore {
    private final DataSource source;
    private final SecretKey key;
    private final SecureRandom random = new SecureRandom();

    public OperationStore(DataSource source, SecretKey key) {
        this.source = Objects.requireNonNull(source, "source");
        this.key = Objects.requireNonNull(key, "key");
        if (!"AES".equals(key.getAlgorithm()) || key.getEncoded().length != 32)
            throw new IllegalArgumentException("A stable 256-bit AES key is required");
    }

    public Prepared prepare(Prepared prepared) {
        return transaction(connection -> {
            Request request = prepared.request();
            try (PreparedStatement insert = statement(connection, """
                    INSERT INTO async_example.operation
                    (operation_id, run_id, prepare_effect_id, request_digest, tool_call_id, tool_name,
                     command_input, implementation_digest, deadline)
                    VALUES (?, ?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """)) {
                insert.setString(1, prepared.operationId());
                insert.setString(2, request.runId());
                insert.setString(3, prepared.prepareEffectId());
                insert.setString(4, request.requestDigest());
                insert.setString(5, request.toolCallId());
                insert.setString(6, request.toolName());
                insert.setString(7, request.input());
                insert.setString(8, request.implementationDigest());
                insert.setObject(9, request.deadline().atOffset(ZoneOffset.UTC));
                insert.executeUpdate();
            }
            Row row;
            try (PreparedStatement original = statement(connection,
                    "SELECT * FROM async_example.operation WHERE run_id=?::uuid FOR UPDATE")) {
                original.setString(1, request.runId());
                try (ResultSet rows = original.executeQuery()) {
                    require(rows.next(), "Original preparation identity conflicts");
                    row = readRow(rows);
                }
            }
            require(row.prepared.equals(prepared), "Prepared operation identity changed");
            return row.prepared;
        });
    }

    /** Called exclusively after the real WAIT_COMMITTED notification was committed. */
    public boolean accept(OutboundEvent event) {
        Objects.requireNonNull(event, "event");
        require(OperationExtensions.PROCESS_CODE.equals(event.processCode()), "Unexpected Process");
        return transaction(connection -> {
            if (!"WAIT_COMMITTED".equals(event.eventType())) {
                acceptNotification(connection, event);
                return false;
            }
            require(event.payload().get("attributes") instanceof Map<?, ?>, "Missing original request attributes");
            Map<?, ?> attributes = (Map<?, ?>) event.payload().get("attributes");
            require(attributes.keySet().equals(Set.of("operationId", "requestDigest", "runId", "deadline")),
                    "Unexpected Wait attributes");
            String operationId = OperationProtocol.digest((String) attributes.get("operationId"));
            Row row = requireRow(connection, operationId, true);
            Prepared prepared = row.prepared;
            require(event.runId().value().equals(prepared.request().runId()), "Wait belongs to another Run");
            require(attributes.get("runId").equals(prepared.request().runId())
                    && attributes.get("requestDigest").equals(prepared.request().requestDigest())
                    && attributes.get("deadline").equals(prepared.request().deadline().toString()),
                    "Wait attributes do not match the original request");
            String token = OperationProtocol.text((String) event.payload().get("waitToken"), 4096);
            if (row.eventId != null) {
                require(row.eventId.equals(event.eventId()) && row.waitId.equals(event.occurrenceId())
                        && token.equals(decrypt(row)), "Duplicate delivery changed the original Wait capability");
                try (PreparedStatement update = statement(connection,
                        "UPDATE async_example.operation SET delivery_attempts=delivery_attempts+1 WHERE operation_id=?")) {
                    update.setString(1, operationId);
                    update.executeUpdate();
                }
                return false;
            }
            // The business authority checks its current permission and its frozen deadline at actual acceptance.
            // A native Wait notification is not itself fresh business dispatch authority.
            Instant acceptedAt = now(connection);
            boolean admitted = !row.revoked && acceptedAt.isBefore(prepared.request().deadline());
            byte[] encrypted = encrypt(prepared, event.eventId(), event.occurrenceId(), token);
            try (PreparedStatement update = statement(connection, """
                    UPDATE async_example.operation SET event_id=?, wait_id=?, token_cipher=?,
                    accepted_at=?,
                    dispatch_count=?, delivery_attempts=1 WHERE operation_id=?
                    """)) {
                update.setObject(1, event.eventId());
                update.setObject(2, event.occurrenceId());
                update.setBytes(3, encrypted);
                update.setTimestamp(4, admitted ? Timestamp.from(acceptedAt) : null);
                update.setInt(5, admitted ? 1 : 0);
                update.setString(6, operationId);
                require(update.executeUpdate() == 1, "Original operation disappeared");
            }
            acceptNotification(connection, event);
            return true;
        });
    }

    /**
     * Authenticated integration entry point. A callback first retains the immutable business fact,
     * then completes only that original native Wait. A lost CF response is retried with the same receipt.
     * INVALID_WAIT_TOKEN is propagated; it must not be reclassified as successful adoption.
     */
    public void complete(DurableProcessEngine engine, String authorizedRunId, Receipt receipt) {
        Row row = retainReceiptRow(authorizedRunId, receipt);
        engine.completeWait(new ProcessRunId(authorizedRunId), new WaitToken(decrypt(row)),
                Map.of("receiptDigest", receipt.receiptDigest()));
    }

    /** Durably accepts an authenticated callback independently of its native Wait acknowledgement. */
    public void retainReceipt(String authorizedRunId, Receipt receipt) {
        retainReceiptRow(authorizedRunId, receipt);
    }

    private Row retainReceiptRow(String authorizedRunId, Receipt receipt) {
        return transaction(connection -> {
            Row original = requireRow(connection, receipt.operationId(), true);
            require(original.prepared.request().runId().equals(authorizedRunId), "Callback belongs to another Run");
            require(original.prepared.request().requestDigest().equals(receipt.requestDigest()),
                    "Callback request identity does not match the original operation");
            require(original.dispatchCount == 1 && original.tokenCipher != null, "Operation was not accepted");
            if (original.receiptDigest != null) {
                require(original.receiptDigest.equals(receipt.receiptDigest())
                        && original.receiptResult.equals(receipt.result()), "Conflicting callback result");
            } else {
                try (PreparedStatement insert = statement(connection, """
                        UPDATE async_example.operation SET receipt_digest=?, receipt_result=? WHERE operation_id=?
                        """)) {
                    insert.setString(1, receipt.receiptDigest());
                    insert.setString(2, receipt.result());
                    insert.setString(3, receipt.operationId());
                    insert.executeUpdate();
                }
            }
            return original;
        });
    }

    public Outcome adopt(Prepared prepared, WaitOutcome waitOutcome, String receiptDigest, String effectId) {
        return transaction(connection -> {
            Row row = requireRow(connection, prepared.operationId(), true);
            require(row.prepared.equals(prepared), "Adoption request does not match the original operation");
            if (row.outcome != null) {
                require(effectId.equals(row.adoptEffectId), "Adoption belongs to another Effect");
                require(waitOutcome == row.outcome.waitOutcome(), "Adoption replay changed the committed Wait outcome");
                if (waitOutcome == WaitOutcome.COMPLETED) {
                    require(row.outcome.receiptDigest().equals(receiptDigest), "Adoption replay changed the original receipt");
                }
                return row.outcome;
            }
            Outcome outcome;
            if (waitOutcome == WaitOutcome.COMPLETED) {
                require(row.receiptDigest != null && row.receiptDigest.equals(receiptDigest),
                        "Completed Wait does not reference the retained original receipt");
                outcome = new Outcome(prepared.operationId(), prepared.request().requestDigest(),
                        waitOutcome, row.receiptDigest, row.receiptResult);
            } else {
                // The remote operation may have finished. A late receipt remains inspectable but is not adopted.
                outcome = new Outcome(prepared.operationId(), prepared.request().requestDigest(),
                        waitOutcome, "", "");
            }
            try (PreparedStatement insert = statement(connection, """
                    UPDATE async_example.operation SET adopt_effect_id=?::uuid, wait_outcome=?,
                    adopted_receipt_digest=?, adopted_result=? WHERE operation_id=?
                    """)) {
                insert.setString(1, effectId);
                insert.setString(2, outcome.waitOutcome().name());
                insert.setString(3, outcome.receiptDigest());
                insert.setString(4, outcome.result());
                insert.setString(5, prepared.operationId());
                insert.executeUpdate();
            }
            return outcome;
        });
    }

    public Optional<Snapshot> snapshotByRun(String runId) {
        return transaction(connection -> {
            try (PreparedStatement select = statement(connection, "SELECT * FROM async_example.operation WHERE run_id=?::uuid")) {
                select.setString(1, runId);
                try (ResultSet rows = select.executeQuery()) {
                    if (!rows.next()) return Optional.empty();
                    Row row = readRow(rows);
                    return Optional.of(new Snapshot(row.prepared, row.dispatchCount, row.deliveryAttempts,
                            Optional.ofNullable(row.receiptDigest), Optional.ofNullable(row.outcome)));
                }
            }
        });
    }
    public record Snapshot(Prepared prepared, int dispatchCount, int deliveryAttempts,
                           Optional<String> receiptDigest, Optional<Outcome> adopted) {}

    public Instant now() { return transaction(OperationStore::now); }

    private static Instant now(Connection connection) throws SQLException {
        try (PreparedStatement query = statement(connection, "SELECT clock_timestamp()");
             ResultSet rows = query.executeQuery()) {
            rows.next();
            return rows.getTimestamp(1).toInstant();
        }
    }

    private static void acceptNotification(Connection connection, OutboundEvent event) throws SQLException {
        try (PreparedStatement insert = statement(connection, """
                INSERT INTO async_example.notification(event_id,run_id,event_type) VALUES (?,?::uuid,?)
                ON CONFLICT (event_id) DO NOTHING
                """)) {
            insert.setObject(1, event.eventId());
            insert.setString(2, event.runId().value());
            insert.setString(3, event.eventType());
            insert.executeUpdate();
        }
        try (PreparedStatement read = statement(connection,
                "SELECT run_id,event_type FROM async_example.notification WHERE event_id=?")) {
            read.setObject(1, event.eventId());
            try (ResultSet rows = read.executeQuery()) {
                require(rows.next() && rows.getString(1).equals(event.runId().value())
                        && rows.getString(2).equals(event.eventType()), "Notification identity changed");
            }
        }
    }

    private static Row requireRow(Connection connection, String operationId, boolean locked) throws SQLException {
        try (PreparedStatement select = statement(connection,
                "SELECT * FROM async_example.operation WHERE operation_id=?" + (locked ? " FOR UPDATE" : ""))) {
            select.setString(1, operationId);
            try (ResultSet rows = select.executeQuery()) {
                require(rows.next(), "Original operation is absent");
                return readRow(rows);
            }
        }
    }
    private static Row readRow(ResultSet rows) throws SQLException {
        Request request = new Request(rows.getString("run_id"), rows.getString("tool_call_id"),
                rows.getString("tool_name"), rows.getString("command_input"), rows.getString("implementation_digest"),
                rows.getObject("deadline", OffsetDateTime.class).toInstant());
        Prepared prepared = new Prepared(request, rows.getString("prepare_effect_id"), rows.getString("operation_id"));
        require(request.requestDigest().equals(rows.getString("request_digest")), "Stored request identity is corrupt");
        String waitOutcome = rows.getString("wait_outcome");
        Outcome outcome = waitOutcome == null ? null : new Outcome(prepared.operationId(), request.requestDigest(),
                WaitOutcome.valueOf(waitOutcome), rows.getString("adopted_receipt_digest"), rows.getString("adopted_result"));
        return new Row(prepared, rows.getObject("event_id", UUID.class), rows.getObject("wait_id", UUID.class),
                rows.getBytes("token_cipher"), rows.getInt("dispatch_count"), rows.getInt("delivery_attempts"),
                rows.getString("receipt_digest"), rows.getString("receipt_result"), rows.getString("adopt_effect_id"),
                outcome, rows.getBoolean("revoked"));
    }
    private record Row(Prepared prepared, UUID eventId, UUID waitId, byte[] tokenCipher, int dispatchCount,
                       int deliveryAttempts, String receiptDigest, String receiptResult, String adoptEffectId,
                       Outcome outcome, boolean revoked) {}

    private byte[] encrypt(Prepared prepared, UUID eventId, UUID waitId, String token) {
        try {
            byte[] nonce = new byte[12];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(aad(prepared, eventId, waitId));
            byte[] ciphertext = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array();
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot retain protected Wait capability", failure);
        }
    }
    private String decrypt(Row row) {
        try {
            byte[] bytes = Objects.requireNonNull(row.tokenCipher, "retained capability");
            require(bytes.length > 28 && bytes.length <= 8192, "Invalid protected capability");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, Arrays.copyOfRange(bytes, 0, 12)));
            cipher.updateAAD(aad(row.prepared, row.eventId, row.waitId));
            return new String(cipher.doFinal(Arrays.copyOfRange(bytes, 12, bytes.length)), StandardCharsets.UTF_8);
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot verify retained Wait capability", failure);
        }
    }
    private static byte[] aad(Prepared prepared, UUID eventId, UUID waitId) {
        return OperationProtocol.hash("async-wait-capability/v1", prepared.request().runId(),
                prepared.operationId(), eventId.toString(), waitId.toString()).getBytes(StandardCharsets.US_ASCII);
    }
    private <T> T transaction(SqlWork<T> work) {
        try (Connection connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = work.apply(connection);
                connection.commit();
                return result;
            } catch (RuntimeException | SQLException failure) {
                try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Business ledger operation failed", failure);
        }
    }
    private static PreparedStatement statement(Connection connection, String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(10);
        return statement;
    }
    private interface SqlWork<T> { T apply(Connection connection) throws SQLException; }
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
