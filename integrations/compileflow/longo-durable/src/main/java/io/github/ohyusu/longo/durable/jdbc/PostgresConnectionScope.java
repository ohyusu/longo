/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.ohyusu.longo.durable.jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;

/**
 * Owns one connection borrowed for Agent-owned PostgreSQL transactions.
 *
 * <p>This is internal Agent storage support, not a CompileFlow provider contract or
 * an application extension. It never creates or advances a native Process Run.
 * Callers retain their SQL, transaction boundaries and exception translation.</p>
 *
 * @author yusu
 */
public final class PostgresConnectionScope implements AutoCloseable {
    private final Connection connection;
    private boolean safeToClose = true;
    private boolean discarded;

    public PostgresConnectionScope(Connection connection) {
        this.connection = Objects.requireNonNull(connection, "connection");
    }

    public Connection connection() {
        return connection;
    }

    /**
     * Keeps an owned transaction's acknowledgement behind PostgreSQL's durable WAL boundary.
     * The setting is transaction-local; every already synchronous mode retains the deployment's standby policy.
     * The transaction owner must establish its isolation level before calling this method.
     *
     * @param connection active transaction whose commit belongs to the caller
     * @param timeoutSeconds the transaction owner's existing SQL timeout, from 1 through 300 seconds
     * @throws IllegalArgumentException if the timeout is not bounded within the storage contract
     * @throws SQLException if no transaction is active or the durability requirement cannot be set
     */
    public static void requireDurableCommit(Connection connection, int timeoutSeconds) throws SQLException {
        if (timeoutSeconds < 1 || timeoutSeconds > 300) {
            throw new IllegalArgumentException("Query timeout must be between 1 and 300 seconds");
        }
        if (connection.getAutoCommit()) {
            throw new SQLException("Durable commit requires an active owned transaction");
        }
        try (var statement = connection.prepareStatement(
                "SELECT set_config('synchronous_commit', CASE current_setting('synchronous_commit') "
                        + "WHEN 'off' THEN 'on' ELSE current_setting('synchronous_commit') END, true)")) {
            statement.setQueryTimeout(timeoutSeconds);
            statement.execute();
        }
    }

    public <T> T inTransaction(int timeoutSeconds, SqlWork<T> work) throws SQLException {
        boolean autoCommit;
        try {
            autoCommit = connection.getAutoCommit();
            if (!autoCommit) {
                throw new SQLException("Agent-owned transaction requires an idle auto-commit connection");
            }
        } catch (SQLException | RuntimeException | Error failure) {
            // This owner cannot begin or reset an active or unreadable borrowed transaction.
            discard(failure);
            throw failure;
        }
        Resolution resolution = Resolution.ACTIVE;
        boolean committing = false;
        Throwable primary = null;
        try {
            safeToClose = false;
            connection.setAutoCommit(false);
            requireDurableCommit(connection, timeoutSeconds);
            T result = work.execute(connection);
            committing = true;
            connection.commit();
            resolution = Resolution.COMMITTED;
            return result;
        } catch (SQLException | RuntimeException | Error failure) {
            primary = failure;
            try {
                connection.rollback();
                // A lost commit acknowledgement remains uncertain even if rollback succeeds.
                resolution = committing ? Resolution.UNCERTAIN : Resolution.ROLLED_BACK;
            } catch (SQLException | RuntimeException | Error rollbackFailure) {
                suppress(failure, rollbackFailure);
                resolution = Resolution.UNCERTAIN;
            }
            throw failure;
        } finally {
            if (resolution == Resolution.COMMITTED || resolution == Resolution.ROLLED_BACK) {
                safeToClose = true;
                restoreSession(current -> {
                    current.setAutoCommit(autoCommit);
                    return null;
                }, primary);
            } else {
                discard(primary);
            }
        }
    }

    /**
     * Restores borrowed session state only while the session is still usable.
     * A failed restoration discards the connection and preserves the original failure.
     */
    public void restoreSession(SqlWork<Void> reset, Throwable primary) throws SQLException {
        // Never issue session reset statements after an uncertain transaction or abort.
        if (discarded) {
            return;
        }
        try {
            reset.execute(connection);
        } catch (SQLException | RuntimeException | Error cleanupFailure) {
            discard(cleanupFailure);
            if (primary != null) {
                suppress(primary, cleanupFailure);
            } else {
                throw cleanupFailure;
            }
        }
    }

    private void discard(Throwable primary) throws SQLException {
        discarded = true;
        safeToClose = false;
        try {
            // JDBC leaves close with an active transaction implementation-defined. Terminate the
            // physical session before returning a connection whose transaction outcome is uncertain.
            connection.abort(Runnable::run);
            safeToClose = true;
        } catch (SQLException | RuntimeException | Error abortFailure) {
            // If abort also fails, quarantine this handle rather than returning it to the pool.
            if (primary != null) {
                suppress(primary, abortFailure);
            } else {
                throw abortFailure;
            }
        }
    }

    @Override
    public void close() throws SQLException {
        if (safeToClose) {
            connection.close();
        }
    }

    private static void suppress(Throwable primary, Throwable cleanup) {
        if (primary != cleanup) {
            primary.addSuppressed(cleanup);
        }
    }

    private enum Resolution {
        ACTIVE,
        COMMITTED,
        ROLLED_BACK,
        UNCERTAIN
    }

    @FunctionalInterface
    public interface SqlWork<T> {
        T execute(Connection connection) throws SQLException;
    }
}
