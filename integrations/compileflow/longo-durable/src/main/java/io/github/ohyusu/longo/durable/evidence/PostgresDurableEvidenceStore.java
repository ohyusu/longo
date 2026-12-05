package io.github.ohyusu.longo.durable.evidence;

import io.github.ohyusu.longo.durable.material.MaterialProtection;
import io.github.ohyusu.longo.durable.jdbc.PostgresConnectionScope;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Tenant-scoped PostgreSQL evidence store. Schema is installed separately by the Host.
 * This store owns neither Run scheduling nor the supplied DataSource.
 */
public final class PostgresDurableEvidenceStore implements DurableEvidenceStore {
    private final DataSource dataSource;
    private final String tenant;
    private final int timeoutSeconds;
    private final Optional<MaterialProtection> protection;

    /**
     * Creates a tenant-scoped evidence store without optional material protection.
     *
     * @param dataSource the Host-owned source of auto-commit connections
     * @param tenant the authorized storage namespace, non-blank and at most 160 characters
     * @param timeoutSeconds the query timeout, between 1 and 300 seconds
     */
    public PostgresDurableEvidenceStore(DataSource dataSource, String tenant, int timeoutSeconds) {
        this(dataSource, tenant, timeoutSeconds, Optional.empty());
    }

    /**
     * Creates a tenant-scoped store with optional protection bound to the same namespace.
     * The Host installs the schema and retains ownership of the DataSource.
     *
     * @param dataSource the Host-owned source of auto-commit connections
     * @param tenant the authorized storage namespace, non-blank and at most 160 characters
     * @param timeoutSeconds the query timeout, between 1 and 300 seconds
     * @param protection the optional material protection for this exact namespace
     */
    public PostgresDurableEvidenceStore(DataSource dataSource, String tenant, int timeoutSeconds,
            Optional<MaterialProtection> protection) {
        this.protection = Objects.requireNonNull(protection, "protection");
        if (protection.isPresent() && !tenant.equals(protection.orElseThrow().identity().storageNamespaceRef())) {
            throw new IllegalArgumentException("Evidence namespace differs from material protection");
        }
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.tenant = identifier(tenant);
        if (timeoutSeconds < 1 || timeoutSeconds > 300) {
            throw new IllegalArgumentException("Query timeout must be between 1 and 300 seconds");
        }
        this.timeoutSeconds = timeoutSeconds;
    }

    @Override
    public void put(String digest, byte[] content) {
        Objects.requireNonNull(content, "content");
        if (content.length > 256 * 1024) {
            throw new IllegalArgumentException("Evidence block exceeds 256 KiB");
        }
        byte[] bytes = content.clone();
        EvidenceDigests.verify(digest, bytes);
        try {
            write(connection -> {
                PostgresMaterialStorage.put(connection, tenant, protection, digest, PostgresMaterialStorage.RUNTIME_SCHEMA,
                        bytes, timeoutSeconds);
                return null;
            });
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    @Override
    public byte[] get(String digest) {
        EvidenceDigests.require(digest);
        try (Connection connection = connection()) {
            return PostgresMaterialStorage.read(connection, tenant, protection, digest,
                    PostgresMaterialStorage.RUNTIME_SCHEMA, timeoutSeconds);
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    @Override
    public Optional<String> receipt(String runId, String effectId, String operation, String requestDigest) {
        EvidenceDigests.require(requestDigest);
        try (Connection connection = connection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT request_digest, result_digest FROM cfa_durable_receipt "
                        + "WHERE tenant = ? AND run_id = ? AND effect_id = ? AND operation = ?")) {
            bindReceipt(statement, runId, effectId, operation);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                if (!requestDigest.equals(result.getString(1))) {
                    throw new IllegalStateException("Effect identity was reused for a different request");
                }
                return Optional.of(EvidenceDigests.require(result.getString(2)));
            }
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    @Override
    public void confirm(String runId, String effectId, String operation, String requestDigest, String resultDigest) {
        EvidenceDigests.require(requestDigest);
        EvidenceDigests.require(resultDigest);
        try {
            write(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO cfa_durable_receipt(tenant, run_id, effect_id, operation, "
                        + "request_digest, result_digest) VALUES (?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (tenant, run_id, effect_id, operation) DO NOTHING")) {
                    bindReceipt(statement, runId, effectId, operation);
                    statement.setString(5, requestDigest);
                    statement.setString(6, resultDigest);
                    statement.executeUpdate();
                }
                return null;
            });
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
        if (!receipt(runId, effectId, operation, requestDigest).orElseThrow().equals(resultDigest)) {
            throw new IllegalStateException("Conflicting Effect observation receipts");
        }
    }

    /** Original selected result and its optional historical adoption proof. @hidden */
    public record SelectedReceipt(String resultRef,Optional<String> adoptionRef) {}

    /** Reads the original receipt using the caller-owned source transaction. @hidden */
    public Optional<SelectedReceipt> selectedReceipt(Connection connection,String runId,String effectId,String operation,String requestDigest)
            throws SQLException {
        if(connection.getAutoCommit())throw new IllegalArgumentException("Selected result requires active source transaction");
        EvidenceDigests.require(requestDigest);
        try(var q=connection.prepareStatement("SELECT request_digest,result_digest,adoption_ref FROM cfa_durable_receipt "
                + "WHERE tenant=? AND run_id=? AND effect_id=? AND operation=?")) {
            bindReceipt(q,runId,effectId,operation);
            try(var r=q.executeQuery()) {
                if(!r.next())return Optional.empty();
                if(!requestDigest.equals(r.getString(1)))throw new IllegalStateException("Effect request identity differs");
                var value=new SelectedReceipt(EvidenceDigests.require(r.getString(2)),Optional.ofNullable(r.getString(3)).map(EvidenceDigests::require));
                if(r.next())throw new IllegalStateException("Ambiguous original result");return Optional.of(value);
            }
        }
    }

    /** Records a selection under the caller's eligibility lock and returns the original winner. @hidden */
    public SelectedReceipt confirmSelected(Connection connection,String runId,String effectId,String operation,String requestDigest,
            String resultDigest,String adoptionDigest) throws SQLException {
        if(connection.getAutoCommit()||connection.isReadOnly())throw new IllegalArgumentException("Selected result requires writable source transaction");
        EvidenceDigests.require(requestDigest);EvidenceDigests.require(resultDigest);EvidenceDigests.require(adoptionDigest);
        try(var q=connection.prepareStatement("INSERT INTO cfa_durable_receipt(tenant,run_id,effect_id,operation,request_digest,result_digest,adoption_ref) "
                + "VALUES(?,?,?,?,?,?,?) ON CONFLICT(tenant,run_id,effect_id,operation) DO NOTHING")) {
            bindReceipt(q,runId,effectId,operation);q.setString(5,requestDigest);q.setString(6,resultDigest);q.setString(7,adoptionDigest);q.executeUpdate();
        }
        return selectedReceipt(connection,runId,effectId,operation,requestDigest).orElseThrow(()->new IllegalStateException("Original result disappeared"));
    }

    private void write(PostgresConnectionScope.SqlWork<Void> work) throws SQLException {
        try (var owner = new PostgresConnectionScope(connection())) {
            Connection connection = owner.connection();
            int isolation = connection.getTransactionIsolation();
            Throwable primary = null;
            try {
                // Namespace and content conflict checks need a fresh view after an insert waits.
                connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                owner.inTransaction(timeoutSeconds, work);
            } catch (SQLException | RuntimeException | Error failure) {
                primary = failure;
                throw failure;
            } finally {
                owner.restoreSession(current -> {
                    current.setTransactionIsolation(isolation);
                    return null;
                }, primary);
            }
        }
    }

    private Connection connection() throws SQLException {
        Connection connection = dataSource.getConnection();
        try {
            if (!connection.getAutoCommit()) {
                throw new SQLException("Evidence storage requires auto-commit connections");
            }
            return connection;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                // Rejected or unreadable transaction state must be invalidated before pool return.
                connection.abort(Runnable::run);
                connection.close();
            } catch (SQLException | RuntimeException | Error cleanup) {
                // If abort fails, keep the unverified handle out of the pool.
                if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private void bindReceipt(PreparedStatement statement, String runId, String effectId, String operation)
            throws SQLException {
        statement.setQueryTimeout(timeoutSeconds);
        statement.setString(1, tenant);
        statement.setString(2, identifier(runId));
        statement.setString(3, identifier(effectId));
        statement.setString(4, identifier(operation));
    }

    private static String identifier(String value) {
        String checked = Objects.requireNonNull(value, "identity");
        if (checked.isBlank() || checked.length() > 160) {
            throw new IllegalArgumentException("Evidence identity must be non-blank and at most 160 characters");
        }
        return checked;
    }

    private static IllegalStateException unavailable(SQLException failure) {
        return new IllegalStateException("Durable evidence storage is unavailable", failure);
    }
}
