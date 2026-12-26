package io.github.ohyusu.longo.durable.business;

import io.github.ohyusu.longo.durable.jdbc.PostgresConnectionScope;
import java.sql.Timestamp;
import java.time.ZoneOffset;
import io.github.ohyusu.longo.api.tool.ToolResult;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Optional application-owned receipt authority for mutations in the same PostgreSQL database.
 * This is a business adapter, not an execution journal or CF scheduler. Install its separate schema
 * in the target business database. Do not expire receipts while a business key can be replayed.
 */
public final class PostgresBusinessReceipts {
    private final DataSource dataSource;
    private final String scope;
    private final int timeoutSeconds;

    /**
     * Binds the receipt authority to its target database and trusted application scope.
     *
     * @param dataSource source of unowned auto-commit connections to the target database
     * @param trustedScope exact namespace accepted by this authority
     * @param timeoutSeconds per-statement timeout, from 1 through 300 seconds
     * @throws IllegalArgumentException if the scope or timeout is invalid
     */
    public PostgresBusinessReceipts(DataSource dataSource, String trustedScope, int timeoutSeconds) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        scope = BusinessOperation.text(trustedScope, "trustedScope");
        if (timeoutSeconds < 1 || timeoutSeconds > 300) {
            throw new IllegalArgumentException("timeoutSeconds must be in [1, 300]");
        }
        this.timeoutSeconds = timeoutSeconds;
    }

    /**
     * Atomically commits the target SQL mutation and its original receipt. The callback may only
     * perform bounded SQL against this connection; no network, CF calls, commit, rollback, close,
     * or changes to transaction/session settings. The callback is trusted application code.
     * A lost commit acknowledgement is resolved by querying/retrying this same business identity.
     *
     * @param operation original business identity in this authority's trusted scope
     * @param mutation bounded target SQL work using the authority-owned transaction
     * @return the exact committed result, or the retained result of the same original operation
     * @throws BusinessConflictException if the key binds another intent or verified results conflict
     * @throws UnresolvedOperationException if this or a related operation still requires verification
     * @throws IllegalStateException if storage fails; this does not prove that commit did not occur
     */
    public String execute(BusinessOperation operation, SqlMutation mutation) {
        requireScope(operation);
        Objects.requireNonNull(mutation, "mutation");
        return transaction(connection -> {
            lockResource(connection, operation);
            Optional<Receipt> old = receipt(connection, operation);
            if (old.isPresent()) {
                if (hasConflictingProof(connection, operation.businessKey())) {
                    throw new BusinessConflictException(
                            "Verified business proofs conflict; automatic replay is blocked");
                }
                return textResult(old.get()).orElseThrow(() -> new UnresolvedOperationException(
                        "The original operation is unresolved; query it instead of executing again"));
            }
            requireResourceAvailable(connection, operation);
            if (!insertUnknown(connection, operation, null)) {
                return receipt(connection, operation).orElseThrow().result.orElseThrow(() -> new UnresolvedOperationException(
                        "The original business operation is unresolved"));
            }
            String result = result(mutation.apply(connection));
            proof(connection, operation, result);
            complete(connection, operation, result);
            return result;
        });
    }

    /**
     * Fixes the exact result and explicit business-effect knowledge in the same target transaction
     * as the mutation. The original resource/key lock is acquired before looking up or creating the
     * receipt. Replays return the existing canonical bytes without calling the mutation again.
     * A receipt is a trusted target assertion; this helper cannot infer a business effect from success.
     */
    public BusinessProof executeReceipt(io.github.ohyusu.longo.durable.material.TargetResource resource,
            BusinessOperation operation, SqlReceiptMutation mutation) {
        requireScope(operation); requireResource(resource, operation); Objects.requireNonNull(mutation, "mutation");
        return transaction(connection -> {
            lockResource(connection, operation);
            Optional<Receipt> old = receipt(connection, operation);
            if (old.isPresent()) return originalProof(connection, resource, operation, old.get());
            requireResourceAvailable(connection, operation);
            if (!insertUnknown(connection, operation, null))
                return originalProof(connection, resource, operation, receipt(connection, operation).orElseThrow());
            MutationResult result = Objects.requireNonNull(mutation.apply(connection), "mutation result");
            var recorded = new io.github.ohyusu.longo.durable.material.BusinessReceipt(
                    resource, operation, result.knowledge(), result.result());
            typedProof(connection, recorded);
            completeReceipt(connection, recorded);
            return BusinessProof.result(recorded);
        });
    }

    /**
     * Queries the original canonical receipt under the full target-resource identity. Missing rows,
     * unresolved rows, and text-only observations never become proof that an operation did not run.
     * This path performs no allocation, completion, mutation or new receipt construction.
     */
    public BusinessProof queryReceipt(io.github.ohyusu.longo.durable.material.TargetResource resource,
            BusinessOperation operation) {
        requireScope(operation); requireResource(resource, operation);
        try (Connection connection = connection()) {
            Optional<Receipt> old = receipt(connection, operation);
            if (old.isEmpty()) return BusinessProof.unresolved(operation, BusinessProof.Kind.UNKNOWN);
            if (hasConflictingProof(connection, operation.businessKey()))
                return BusinessProof.unresolved(operation, BusinessProof.Kind.OPERATION_CONFLICT);
            if (old.get().typed().isEmpty())
                return BusinessProof.unresolved(operation, BusinessProof.Kind.UNVERIFIABLE);
            var recorded = old.get().typed().orElseThrow();
            if (!resource.equals(recorded.resource())) throw new BusinessConflictException("Receipt target identity differs");
            return BusinessProof.result(recorded);
        } catch (SQLException failure) { throw unavailable(failure); }
    }

    /**
     * Records a separately verified claim about an already fixed typed receipt. Contradictory
     * knowledge or result bytes are retained as conflicting evidence. Once proofs conflict, even
     * a later confirmation matching the immutable first receipt reports the conflict.
     * This does not turn absence into non-execution or authorize another target dispatch.
     */
    public void confirmReceipt(io.github.ohyusu.longo.durable.material.BusinessReceipt verified) {
        Objects.requireNonNull(verified); requireScope(verified.operation());
        boolean conflict = transaction(connection -> {
            lockResource(connection, verified.operation());
            var original = receipt(connection, verified.operation()).orElseThrow(
                    () -> new UnresolvedOperationException("No original typed receipt is available")).typed().orElseThrow(
                    () -> new UnresolvedOperationException("An original typed receipt is required"));
            if (!original.resource().equals(verified.resource()))
                throw new BusinessConflictException("Verified receipt target identity differs");
            typedProof(connection, verified);
            return !original.digest().equals(verified.digest())
                    || hasConflictingProof(connection, verified.operation().businessKey());
        });
        if (conflict) throw new BusinessConflictException("Conflicting typed proof retained without replacing the original receipt");
    }

    private BusinessProof originalProof(Connection connection,
            io.github.ohyusu.longo.durable.material.TargetResource resource,
            BusinessOperation operation, Receipt old) throws SQLException {
        if (hasConflictingProof(connection, operation.businessKey()))
            throw new BusinessConflictException("Verified business receipts conflict; automatic replay is blocked");
        var recorded = old.typed().orElseThrow(
                () -> new UnresolvedOperationException("Original operation has no typed receipt; query it without redispatch"));
        if (!recorded.resource().equals(resource)) throw new BusinessConflictException("Receipt target identity differs");
        return BusinessProof.result(recorded);
    }

    private static void requireResource(io.github.ohyusu.longo.durable.material.TargetResource resource,
            BusinessOperation operation) {
        if (!Objects.requireNonNull(resource).resourceId().equals(operation.resourceKey()))
            throw new IllegalArgumentException("Business operation differs from target resource");
    }

    /**
     * Commits an unresolved remote operation before issuing a non-transactional request.
     * Returns true only to the first issuer; retries must query the original handle/key.
     * A false result never authorizes another dispatch.
     *
     * @param operation exact original operation to register before provider dispatch
     * @return whether this call registered the original unresolved operation
     * @throws BusinessConflictException if the key already binds another exact intent
     * @throws UnresolvedOperationException if a related mutation prevents a new registration
     */
    public boolean registerExternal(BusinessOperation operation) {
        requireScope(operation);
        return transaction(connection -> {
            lockResource(connection, operation);
            if (receipt(connection, operation).isPresent()) {
                return false;
            }
            requireResourceAvailable(connection, operation);
            if (!insertUnknown(connection, operation, null)) {
                receipt(connection, operation).orElseThrow();
                return false;
            }
            return true;
        });
    }

    /**
     * Authorizes a finite-window retry using the first persisted target-contract deadline.
     * Configuration changes cannot extend it. This check cannot revoke a request already handed
     * to a remote provider: a paused old request may arrive after its retention window expires.
     * Such a provider offers a weaker contract than a permanent target receipt.
     *
     * @param operation exact original business identity
     * @param guaranteedRetention provider guarantee, from one millisecond through 365 days
     * @return the original deadline while the unresolved operation's finite window is still open;
     *         empty for a completed operation, absent finite-window contract or expired window
     * @throws IllegalArgumentException if the retention duration is outside the supported range
     * @throws BusinessConflictException if the key already binds another exact intent
     */
    public Optional<Instant> finiteRetryPermit(BusinessOperation operation, Duration guaranteedRetention) {
        requireScope(operation);
        Objects.requireNonNull(guaranteedRetention, "guaranteedRetention");
        long millis = guaranteedRetention.toMillis();
        if (millis < 1 || millis > Duration.ofDays(365).toMillis()) {
            throw new IllegalArgumentException("guaranteedRetention must be positive and at most 365 days");
        }
        return transaction(connection -> {
            lockResource(connection, operation);
            Optional<Receipt> old = receipt(connection, operation);
            if (old.isEmpty()) {
                requireResourceAvailable(connection, operation);
                insertUnknown(connection, operation, millis);
                old = receipt(connection, operation);
            }
            Receipt exact = old.orElseThrow();
            if (exact.result.isPresent() || exact.retryUntil.isEmpty()) {
                return Optional.empty();
            }
            try (PreparedStatement statement = statement(connection, "SELECT clock_timestamp() < ?")) {
                statement.setObject(1, exact.retryUntil.get().atOffset(ZoneOffset.UTC));
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    return rows.getBoolean(1) ? exact.retryUntil : Optional.empty();
                }
            }
        });
    }

    /**
     * Saves a verified original-operation result without re-executing its business mutation.
     *
     * @param operation exact previously registered business identity
     * @param verifiedResult authenticated original-operation result, at most 1 MiB in UTF-8
     * @throws BusinessConflictException if the key binds another intent or any verified results conflict
     * @throws IllegalStateException if no original operation is registered or storage fails
     */
    public void confirm(BusinessOperation operation, String verifiedResult) {
        requireScope(operation);
        String exact = result(verifiedResult);
        boolean conflict = transaction(connection -> {
            lockResource(connection, operation);
            Receipt old = receipt(connection, operation)
                .orElseThrow(() -> new IllegalStateException("No original business operation was registered"));
            if (old.typed().isPresent())
                throw new BusinessConflictException("Typed receipts require typed proof confirmation");
            proof(connection, operation, exact);
            if ((old.result.isPresent() && !old.result.get().equals(exact))
                    || hasConflictingProof(connection, operation.businessKey())) {
                return true;
            }
            complete(connection, operation, exact);
            return false;
        });
        if (conflict) {
            throw new BusinessConflictException("Conflicting proof was retained without replacing the original receipt");
        }
    }

    /**
     * Missing or unresolved receipt is UNKNOWN, never proof that an operation did not execute.
     *
     * @param operation exact original operation in the trusted scope
     * @return verified result or conflict proof, otherwise UNKNOWN
     * @throws BusinessConflictException if the key already binds another exact intent
     */
    public BusinessProof query(BusinessOperation operation) {
        requireScope(operation);
        try (Connection connection = connection()) {
            Optional<Receipt> receipt = receipt(connection, operation);
            if (hasConflictingProof(connection, operation.businessKey())) {
                return BusinessProof.unresolved(operation, BusinessProof.Kind.OPERATION_CONFLICT);
            }
            if (receipt.isPresent() && receipt.get().typed().isPresent())
                return BusinessProof.result(receipt.get().typed().orElseThrow());
            return receipt.flatMap(value -> value.result)
                    .map(value -> BusinessProof.result(operation, ToolResult.success(value)))
                    .orElseGet(() -> BusinessProof.unresolved(operation, BusinessProof.Kind.UNKNOWN));
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    /**
     * Immutable original receipt for audit; current risk must still be checked with query.
     *
     * @param operation exact original business identity
     * @return the retained original result, if present; absence is not non-execution proof
     * @throws BusinessConflictException if the key already binds another exact intent
     */
    public Optional<String> canonicalReceipt(BusinessOperation operation) {
        requireScope(operation);
        try (Connection connection = connection()) {
            return receipt(connection, operation).flatMap(PostgresBusinessReceipts::textResult);
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    /**
     * Read/query operations remain available while a related business mutation is unresolved.
     *
     * @param resourceKey exact resource identity within this authority's scope
     * @return whether any related operation lacks a result or has conflicting verified proofs
     */
    public boolean hasUnresolvedMutation(String resourceKey) {
        BusinessOperation.text(resourceKey, "resourceKey");
        try (Connection connection = connection();
                PreparedStatement statement = statement(connection,
                        "SELECT 1 FROM cfa_business_receipt r WHERE scope=? AND resource_key=? AND "
                        + "(result_text IS NULL OR (SELECT count(*) FROM cfa_business_result_proof p "
                        + "WHERE p.scope=r.scope AND p.business_key=r.business_key)>1) LIMIT 1")) {
            statement.setString(1, scope);
            statement.setString(2, resourceKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    private Optional<Receipt> receipt(Connection connection, BusinessOperation operation) throws SQLException {
        try (PreparedStatement statement = statement(connection,
                "SELECT resource_key,intent_digest,result_text,retry_until,receipt_json,receipt_digest FROM cfa_business_receipt WHERE scope=? AND business_key=?")) {
            statement.setString(1, scope);
            statement.setString(2, operation.businessKey());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                if (!operation.resourceKey().equals(rows.getString(1))
                        || !operation.intentDigest().equals(rows.getString(2))) {
                    throw new BusinessConflictException("Business key already belongs to a different exact intent");
                }
                String result = rows.getString(3), encoded = rows.getString(5), digest = rows.getString(6);
                if ((encoded == null) != (digest == null)) throw new BusinessConflictException("Incomplete typed receipt storage");
                Optional<io.github.ohyusu.longo.durable.material.BusinessReceipt> typed = Optional.empty();
                if (encoded != null) {
                    var exact = io.github.ohyusu.longo.durable.material.BusinessReceipt.read(
                            encoded.getBytes(StandardCharsets.UTF_8), "sha256:" + digest);
                    if (!exact.operation().equals(operation) || !new String(exact.resultBytes(), StandardCharsets.UTF_8).equals(result))
                        throw new BusinessConflictException("Typed receipt differs from its original operation or result");
                    typed = Optional.of(exact);
                }
                return Optional.of(new Receipt(Optional.ofNullable(result),
                        Optional.ofNullable(rows.getTimestamp(4)).map(Timestamp::toInstant), typed));
            }
        }
    }

    private void lockResource(Connection connection, BusinessOperation operation) throws SQLException {
        try (PreparedStatement insert = statement(connection,
                "INSERT INTO cfa_business_resource(scope,resource_key) VALUES (?,?) ON CONFLICT DO NOTHING")) {
            insert.setString(1, scope);
            insert.setString(2, operation.resourceKey());
            insert.executeUpdate();
        }
        try (PreparedStatement lock = statement(connection,
                "SELECT resource_key FROM cfa_business_resource WHERE scope=? AND resource_key=? FOR UPDATE")) {
            lock.setString(1, scope);
            lock.setString(2, operation.resourceKey());
            try (ResultSet rows = lock.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("Business resource lock disappeared");
                }
            }
        }
    }

    private void requireResourceAvailable(Connection connection, BusinessOperation operation) throws SQLException {
        try (PreparedStatement statement = statement(connection,
                "SELECT 1 FROM cfa_business_receipt r WHERE scope=? AND resource_key=? AND "
                + "(result_text IS NULL OR (SELECT count(*) FROM cfa_business_result_proof p "
                + "WHERE p.scope=r.scope AND p.business_key=r.business_key)>1) LIMIT 1")) {
            statement.setString(1, scope);
            statement.setString(2, operation.resourceKey());
            try (ResultSet rows = statement.executeQuery()) {
                if (rows.next()) {
                    throw new UnresolvedOperationException("A related business mutation requires verification");
                }
            }
        }
    }

    private void proof(Connection connection, BusinessOperation operation, String result) throws SQLException {
        try (PreparedStatement insert = statement(connection,
                "INSERT INTO cfa_business_result_proof(scope,business_key,proof_digest,result_text) VALUES (?,?,?,?) "
                + "ON CONFLICT DO NOTHING")) {
            insert.setString(1, scope);
            insert.setString(2, operation.businessKey());
            insert.setString(3, BusinessOperation.digest(result));
            insert.setString(4, result);
            insert.executeUpdate();
        }
    }

    private void typedProof(Connection connection,
            io.github.ohyusu.longo.durable.material.BusinessReceipt receipt) throws SQLException {
        try (PreparedStatement insert = statement(connection,
                "INSERT INTO cfa_business_result_proof(scope,business_key,proof_digest,result_text,receipt_json) VALUES (?,?,?,?,?) "
                + "ON CONFLICT DO NOTHING")) {
            insert.setString(1, scope); insert.setString(2, receipt.operation().businessKey());
            insert.setString(3, receipt.digest().substring(7));
            insert.setString(4, new String(receipt.resultBytes(), StandardCharsets.UTF_8));
            insert.setString(5, new String(receipt.bytes(), StandardCharsets.UTF_8)); insert.executeUpdate();
        }
    }

    private void completeReceipt(Connection connection,
            io.github.ohyusu.longo.durable.material.BusinessReceipt receipt) throws SQLException {
        try (PreparedStatement update = statement(connection,
                "UPDATE cfa_business_receipt SET result_text=?,receipt_json=?,receipt_digest=? "
                + "WHERE scope=? AND business_key=? AND result_text IS NULL AND receipt_json IS NULL")) {
            update.setString(1, new String(receipt.resultBytes(), StandardCharsets.UTF_8));
            update.setString(2, new String(receipt.bytes(), StandardCharsets.UTF_8));
            update.setString(3, receipt.digest().substring(7)); update.setString(4, scope);
            update.setString(5, receipt.operation().businessKey());
            if (update.executeUpdate() != 1) throw new BusinessConflictException("Original receipt completion was not unique");
        }
    }

    private boolean hasConflictingProof(Connection connection, String businessKey) throws SQLException {
        try (PreparedStatement query =
                statement(connection, "SELECT count(*) FROM cfa_business_result_proof WHERE scope=? AND business_key=?")) {
            query.setString(1, scope);
            query.setString(2, businessKey);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1) > 1;
            }
        }
    }

    private boolean insertUnknown(Connection connection, BusinessOperation operation, Long retryWindowMillis)
            throws SQLException {
        try (PreparedStatement insert = statement(connection,
                "INSERT INTO cfa_business_receipt(scope,business_key,resource_key,intent_digest,retry_until) "
                + "VALUES (?,?,?,?,CASE WHEN ?::bigint IS NULL THEN NULL ELSE clock_timestamp() + (? * interval '1 millisecond') END) "
                + "ON CONFLICT(scope,business_key) DO NOTHING")) {
            insert.setString(1, scope);
            insert.setString(2, operation.businessKey());
            insert.setString(3, operation.resourceKey());
            insert.setString(4, operation.intentDigest());
            insert.setObject(5, retryWindowMillis);
            insert.setObject(6, retryWindowMillis);
            return insert.executeUpdate() == 1;
        }
    }

    private void complete(Connection connection, BusinessOperation operation, String result) throws SQLException {
        try (PreparedStatement update = statement(connection,
                "UPDATE cfa_business_receipt SET result_text=? WHERE scope=? AND business_key=? AND result_text IS NULL")) {
            update.setString(1, result);
            update.setString(2, scope);
            update.setString(3, operation.businessKey());
            update.executeUpdate();
        }
    }

    private <T> T transaction(Transaction<T> work) {
        try (var owned = new PostgresConnectionScope(connection())) {
            Connection connection = owned.connection();
            int isolation = connection.getTransactionIsolation();
            Throwable primary = null;
            try {
                connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                return owned.inTransaction(timeoutSeconds, work::apply);
            } catch (SQLException | RuntimeException | Error failure) {
                primary = failure;
                throw failure;
            } finally {
                owned.restoreSession(current -> {
                    current.setTransactionIsolation(isolation);
                    return null;
                }, primary);
            }
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    private Connection connection() throws SQLException {
        Connection connection = dataSource.getConnection();
        try {
            if (!connection.getAutoCommit()) {
                throw new IllegalStateException("Business authority requires an unowned auto-commit connection");
            }
            return connection;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                connection.abort(Runnable::run);
                connection.close();
            } catch (SQLException | RuntimeException | Error cleanup) {
                // Quarantine if abort did not confirm termination.
                if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private PreparedStatement statement(Connection connection, String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(timeoutSeconds);
        return statement;
    }

    private void requireScope(BusinessOperation operation) {
        if (!scope.equals(Objects.requireNonNull(operation, "operation").scope())) {
            throw new IllegalArgumentException("Business operation is outside the trusted scope");
        }
    }

    private static String result(String result) {
        String exact = Objects.requireNonNull(result, "result");
        if (exact.getBytes(StandardCharsets.UTF_8).length > 1_048_576) {
            throw new IllegalArgumentException("Business receipt exceeds 1 MiB");
        }
        return exact;
    }

    private static IllegalStateException unavailable(SQLException cause) {
        return new IllegalStateException("Business receipt storage failed; verify the original business key before "
                + "retrying", cause);
    }

    /**
     * Bounded target SQL mutation participating in the receipt authority's transaction.
     */
    @FunctionalInterface
    public interface SqlMutation {
        /**
         * Performs target SQL work without taking ownership of connection or transaction lifecycle.
         *
         * @param connection borrowed authority connection; do not commit, roll back, close or use for network work
         * @return exact non-null result for the receipt, at most 1 MiB in UTF-8
         * @throws SQLException if the target SQL cannot complete
         */
        String apply(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    private interface Transaction<T> {
        T apply(Connection connection) throws SQLException;
    }

    private record Receipt(Optional<String> result, Optional<Instant> retryUntil,
            Optional<io.github.ohyusu.longo.durable.material.BusinessReceipt> typed) {}

    /** Text-only audit view; a resource-bearing payload must use queryReceipt to avoid content loss. */
    private static Optional<String> textResult(Receipt receipt) {
        return receipt.typed().map(value -> value.result().requireTextOnly()).or(() -> receipt.result());
    }

    /** Explicit target-owned effect conclusion; a successful Tool result alone supplies no effect knowledge. */
    public record MutationResult(io.github.ohyusu.longo.durable.material.BusinessReceipt.Knowledge knowledge,
            ToolResult result) {
        public MutationResult { Objects.requireNonNull(knowledge); Objects.requireNonNull(result); }
    }

    /** Bounded target SQL only, on the authority-owned transaction; never commit, close, or call a remote service. */
    @FunctionalInterface
    public interface SqlReceiptMutation { MutationResult apply(Connection connection) throws SQLException; }

    /**
     * The original key/intent or verified operation results conflict; automatic replay is blocked.
     */
    public static final class BusinessConflictException extends IllegalStateException {
        /**
         * Creates a conflict failure for the verified business inconsistency.
         *
         * @param message explanation of the conflicting identity or proof
         */
        public BusinessConflictException(String message) {
            super(message);
        }
    }

    /**
     * A related original operation remains unresolved and must be verified before another mutation.
     */
    public static final class UnresolvedOperationException extends IllegalStateException {
        /**
         * Creates an unresolved-operation failure.
         *
         * @param message explanation of the original operation requiring verification
         */
        public UnresolvedOperationException(String message) {
            super(message);
        }
    }
}
