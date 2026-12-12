package io.github.ohyusu.longo.session.postgres;

import io.github.ohyusu.longo.api.identity.ExactTextEncoding;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionConflictException;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import io.github.ohyusu.longo.session.codec.SessionEntryCodec;
import io.github.ohyusu.longo.session.codec.SessionEntryCodecException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import javax.sql.DataSource;

/**
 * Generation-two PostgreSQL-backed append-only session store.
 *
 * <p>Each instance is permanently scoped to one namespace. A normal row lock,
 * held only for the append transaction, serializes writers of the same
 * session. Readers use one repeatable-read transaction so the version and
 * entries always come from the same committed database snapshot.
 *
 * <p>Complete version-five entry bytes are retained without database JSON
 * conversion. The logical byte charge is the complete entry length plus one
 * JSONL separator, not PostgreSQL disk usage. This store validates the installed
 * generation and the ordinary logged-table persistence of its three authority tables
 * before every operation. Migration history alone does not establish this physical contract.
 *
 * <p>The host-owned DataSource must supply idle, auto-commit connections. Each
 * call owns its acquired connection lease and a new transaction, never a
 * transaction already started by the host. A non-auto-commit connection is
 * rejected before changing its state. Rejected and unresolved loans are physically
 * aborted before their logical handles are closed; failed abort quarantines the
 * handle instead of returning pending work to a connection pool.
 *
 * <p>This adapter performs JDBC work on the calling thread. Applications that
 * require non-blocking I/O should schedule calls at their own boundary rather
 * than letting the store own a hidden executor.
 */
public final class PostgresSessionStore implements SessionStore {
    /**
     * Flyway location shipped in this artifact.
     */
    public static final String MIGRATION_LOCATION = "classpath:db/migration/longo-session";
    /**
     * Dedicated Flyway history table, isolated from application versions.
     */
    public static final String MIGRATION_HISTORY_TABLE = "compileflow_agent_session_schema_history";
    private static final long MAX_CONFIGURED_SESSION_BYTES = 64L * 1024 * 1024;
    private static final int MAX_CONFIGURED_ENTRIES = 100_000;
    private static final Duration DEFAULT_STATEMENT_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration DEFAULT_LOCK_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration MAX_TIMEOUT = Duration.ofMinutes(10);
    private static final String SELECT_SCHEMA =
            "SELECT singleton, generation, entry_schema FROM compileflow_agent_session_schema";
    private static final String SELECT_PERSISTENCE =
            """
            SELECT expected.name, actual.relkind, actual.relpersistence
              FROM (VALUES ('compileflow_agent_session_schema'),
                           ('compileflow_agent_session'),
                           ('compileflow_agent_session_entry')) AS expected(name)
              LEFT JOIN pg_catalog.pg_class AS actual
                ON actual.oid = pg_catalog.to_regclass(expected.name)
            """;
    private static final String SELECT_HEADER =
            """
            SELECT version, payload_bytes
              FROM compileflow_agent_session
             WHERE namespace_key = ? AND session_key = ?
            """;
    private static final String LOCK_HEADER = SELECT_HEADER + " FOR UPDATE";
    /**
     * Recomputes the logical session charge from the append-only entries. The
     * header is a cached projection, so every operation verifies that it still
     * agrees with the authoritative rows before using it for limits or cursors.
     */
    private static final String SELECT_SESSION_AGGREGATE =
            "SELECT count(*) AS entry_count, COALESCE(max(sequence), 0) AS last_sequence, "
                    + "COALESCE(sum(payload_bytes), 0) AS payload_bytes "
                    + "FROM compileflow_agent_session_entry WHERE namespace_key = ? AND session_key = ?";
    private static final String INSERT_HEADER =
            """
            INSERT INTO compileflow_agent_session (
                namespace_key, session_key, version, payload_bytes
            ) VALUES (?, ?, 0, 0)
            ON CONFLICT (namespace_key, session_key) DO NOTHING
            """;
    private static final String SELECT_ENTRIES_PAGE =
            """
            SELECT sequence, message_key, entry_schema,
                   octet_length(entry_payload) AS entry_length, payload_bytes, entry_payload
              FROM compileflow_agent_session_entry
             WHERE namespace_key = ? AND session_key = ?
               AND sequence >= ? AND sequence <= ?
             ORDER BY sequence
             LIMIT ?
            """;
    private static final String INSERT_ENTRY =
            """
            INSERT INTO compileflow_agent_session_entry (
                namespace_key, session_key, sequence, message_key, entry_schema, entry_payload
            ) VALUES (?, ?, ?, ?, ?, ?)
            """;
    private static final String UPDATE_HEADER =
            """
            UPDATE compileflow_agent_session
               SET version = ?, payload_bytes = ?,
                   updated_at = clock_timestamp()
             WHERE namespace_key = ? AND session_key = ? AND version = ?
            """;
    private final DataSource dataSource;
    private final byte[] namespaceKey;
    private final long maxSessionBytes;
    private final int maxEntries;
    private final long statementTimeoutMillis;
    private final long lockTimeoutMillis;

    /**
     * Creates a namespaced store with conservative capacity and timeout defaults.
     *
     * @param dataSource host-owned JDBC connection source
     * @param namespace stable tenant/application isolation key
     */
    public PostgresSessionStore(DataSource dataSource, String namespace) {
        this(dataSource, namespace, MAX_CONFIGURED_SESSION_BYTES, MAX_CONFIGURED_ENTRIES, DEFAULT_STATEMENT_TIMEOUT,
                DEFAULT_LOCK_TIMEOUT);
    }

    /**
     * Creates a namespaced store with explicit capacities and default timeouts.
     *
     * @param dataSource host-owned JDBC connection source
     * @param namespace stable tenant/application isolation key
     * @param maxSessionBytes maximum sum of complete entry lengths plus one separator per entry
     * @param maxEntries maximum entries in one session
     */
    public PostgresSessionStore(DataSource dataSource, String namespace, long maxSessionBytes, int maxEntries) {
        this(dataSource, namespace, maxSessionBytes, maxEntries, DEFAULT_STATEMENT_TIMEOUT, DEFAULT_LOCK_TIMEOUT);
    }

    /**
     * Creates a namespaced store with explicit capacities and bounded waits.
     *
     * @param dataSource host-owned JDBC connection source
     * @param namespace stable tenant/application isolation key
     * @param maxSessionBytes maximum sum of complete entry lengths plus one separator per entry
     * @param maxEntries maximum entries in one session
     * @param statementTimeout maximum duration of a store SQL statement
     * @param lockTimeout maximum duration waiting for a session row lock
     */
    public PostgresSessionStore(DataSource dataSource, String namespace, long maxSessionBytes, int maxEntries,
            Duration statementTimeout, Duration lockTimeout) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.namespaceKey = key(ApiValues.requireText(namespace, "namespace", 160));
        if (maxSessionBytes < 1_024 || maxSessionBytes > MAX_CONFIGURED_SESSION_BYTES) {
            throw new IllegalArgumentException("maxSessionBytes must be in [1 KiB, 64 MiB]");
        }
        if (maxEntries < 1 || maxEntries > MAX_CONFIGURED_ENTRIES) {
            throw new IllegalArgumentException("maxEntries must be in [1, 100000]");
        }
        this.maxSessionBytes = maxSessionBytes;
        this.maxEntries = maxEntries;
        this.statementTimeoutMillis = timeoutMillis(statementTimeout, "statementTimeout");
        this.lockTimeoutMillis = timeoutMillis(lockTimeout, "lockTimeout");
        if (lockTimeoutMillis > statementTimeoutMillis) {
            throw new IllegalArgumentException("lockTimeout must not exceed statementTimeout");
        }
    }

    @Override
    public CompletionStage<SessionHead> head(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        try {
            return CompletableFuture.completedFuture(loadHead(sessionId));
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    @Override
    public CompletionStage<SessionPage> page(SessionCursor cursor, int maxEntries) {
        Objects.requireNonNull(cursor, "cursor");
        if (maxEntries < 1 || maxEntries > SessionStore.MAX_PAGE_ENTRIES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("maxEntries must be in [1, 100000]"));
        }
        try {
            return CompletableFuture.completedFuture(loadPage(cursor, maxEntries));
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    @Override
    public CompletionStage<SessionCommit> append(SessionId sessionId, long expectedVersion, List<SessionEntry> entries) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(entries, "entries");
        try {
            if (entries.size() > maxEntries) {
                throw rejected("session.too-many-entries", "Session exceeds configured entry limit");
            }
            List<SessionEntry> appended = List.copyOf(entries);
            SessionCommit result = appended.isEmpty()
                    ? verifyEmptyAppend(sessionId, expectedVersion)
                    : appendEntries(sessionId, expectedVersion, prepareEntries(sessionId, appended));
            return CompletableFuture.completedFuture(result);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private SessionCommit verifyEmptyAppend(SessionId sessionId, long expectedVersion) {
        SessionHead current = loadHead(sessionId);
        requireVersion(expectedVersion, current.version());
        return new SessionCommit(current, expectedVersion, 0);
    }

    private SessionHead loadHead(SessionId sessionId) {
        return transaction(false, connection -> {
            Header header = selectHeader(connection, sessionId, false);
            if (header == null) {
                validateAbsentSession(connection, sessionId);
                return SessionHead.empty(sessionId);
            }
            validateHeader(header);
            validateSessionAggregate(connection, sessionId, header);
            return new SessionHead(sessionId, header.version());
        });
    }

    private SessionPage loadPage(SessionCursor cursor, int maxEntries) {
        SessionId sessionId = cursor.sessionId();
        return transaction(false, connection -> {
            Header header = selectHeader(connection, sessionId, false);
            long currentVersion = 0;
            if (header != null) {
                validateHeader(header);
                validateSessionAggregate(connection, sessionId, header);
                currentVersion = header.version();
            } else {
                validateAbsentSession(connection, sessionId);
            }
            SessionCursor bound = cursor.bound() ? cursor : cursor.bind(currentVersion);
            if (bound.snapshotVersion() > currentVersion) {
                throw invalidData("Cursor snapshot is newer than the session head");
            }
            List<SessionEntry> selected = selectEntriesPage(connection, bound, maxEntries + 1);
            boolean hasMore = selected.size() > maxEntries;
            List<SessionEntry> entries = selected.stream().limit(maxEntries).toList();
            long returnedNext = addExact(bound.nextSequence(), entries.size());
            if (!hasMore && returnedNext != addExact(bound.snapshotVersion(), 1)) {
                throw invalidData("Session version does not equal persisted entry count");
            }
            Optional<SessionCursor> next = hasMore
                    ? Optional.of(new SessionCursor(sessionId, bound.snapshotVersion(), returnedNext))
                    : Optional.empty();
            return new SessionPage(new SessionHead(sessionId, bound.snapshotVersion()), bound, entries, next);
        });
    }

    private SessionCommit appendEntries(SessionId sessionId, long expectedVersion, List<PreparedEntry> appended) {
        return transaction(true, connection -> {
            insertHeader(connection, sessionId);
            Header header = selectHeader(connection, sessionId, true);
            if (header == null) {
                throw invalidData("Inserted session header could not be loaded");
            }
            validateHeader(header);
            validateSessionAggregate(connection, sessionId, header);
            requireVersion(expectedVersion, header.version());
            validateSequences(expectedVersion, appended);
            long newVersion = boundedVersion(header.version(), appended.size());
            long newPayloadBytes = boundedPayload(header.payloadBytes(), appended);
            insertEntries(connection, sessionId, appended);
            updateHeader(connection, sessionId, header.version(), newVersion, newPayloadBytes);
            return new SessionCommit(new SessionHead(sessionId, newVersion), expectedVersion, appended.size());
        });
    }

    private <T> T transaction(boolean writing, TransactionWork<T> work) {
        Connection connection = null;
        boolean transactionStarted = false;
        boolean commitAttempted = false;
        boolean safeToClose = false;
        try {
            connection = dataSource.getConnection();
            if (!connection.getAutoCommit()) {
                throw new PostgresSessionStoreException("session.connection-state-invalid",
                        "Session store requires an idle auto-commit connection");
            }
            connection.setAutoCommit(false);
            transactionStarted = true;
            connection.setTransactionIsolation(
                    writing ? Connection.TRANSACTION_READ_COMMITTED : Connection.TRANSACTION_REPEATABLE_READ);
            configureTimeouts(connection);
            validateSchema(connection);
            T result = work.run(connection);
            commitAttempted = true;
            connection.commit();
            safeToClose = true;
            return result;
        } catch (SQLException failure) {
            if (commitAttempted) {
                rollbackQuietly(connection);
                throw commitUncertain();
            }
            if (transactionStarted) {
                safeToClose = rollbackQuietly(connection);
                if (!safeToClose) {
                    throw rollbackUncertain();
                }
            }
            throw writing ? appendFailure(failure) : storageFailure(failure);
        } catch (RuntimeException failure) {
            if (commitAttempted) {
                rollbackQuietly(connection);
                throw commitUncertain();
            }
            if (transactionStarted) {
                safeToClose = rollbackQuietly(connection);
                if (!safeToClose) {
                    throw rollbackUncertain();
                }
            }
            throw detachedFailure(failure);
        } finally {
            // Pool close/reset may commit pending work. Rejected or unresolved loans must be
            // physically aborted first; a failed abort quarantines the handle.
            if (connection != null && (safeToClose || abortQuietly(connection))) {
                closeQuietly(connection);
            }
        }
    }

    private static void validateSchema(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_PERSISTENCE);
                ResultSet rows = statement.executeQuery()) {
            int found = 0;
            while (rows.next()) {
                if (!"r".equals(rows.getString(2)) || !"p".equals(rows.getString(3))) {
                    throw unsupportedSchema();
                }
                found++;
            }
            if (found != 3) {
                throw unsupportedSchema();
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(SELECT_SCHEMA);
                ResultSet rows = statement.executeQuery()) {
            if (!rows.next() || !rows.getBoolean("singleton") || rows.wasNull() || rows.getInt("generation") != 2
                    || !SessionEntryCodec.SCHEMA.equals(rows.getString("entry_schema")) || rows.next()) {
                throw unsupportedSchema();
            }
        } catch (SQLException failure) {
            if ("42P01".equals(failure.getSQLState()) || "42703".equals(failure.getSQLState())) {
                throw unsupportedSchema();
            }
            throw failure;
        }
    }

    private Header selectHeader(Connection connection, SessionId sessionId, boolean lock) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(lock ? LOCK_HEADER : SELECT_HEADER)) {
            bindIdentity(statement, sessionId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                long version = rows.getLong("version");
                if (rows.wasNull()) {
                    throw invalidData("Session header version is absent");
                }
                long charge = rows.getLong("payload_bytes");
                if (rows.wasNull()) {
                    throw invalidData("Session header charge is absent");
                }
                Header result = new Header(version, charge);
                if (rows.next()) {
                    throw invalidData("Duplicate session header");
                }
                return result;
            }
        }
    }

    private void validateAbsentSession(Connection connection, SessionId sessionId) throws SQLException {
        SessionAggregate aggregate = selectSessionAggregate(connection, sessionId);
        if (aggregate.entryCount() != 0 || aggregate.payloadBytes() != 0) {
            throw invalidData("Session entries exist without a session header");
        }
    }

    private void validateSessionAggregate(Connection connection, SessionId sessionId, Header header)
            throws SQLException {
        SessionAggregate aggregate = selectSessionAggregate(connection, sessionId);
        if (aggregate.entryCount() != header.version()
                || aggregate.payloadBytes() != header.payloadBytes()) {
            throw invalidData("Session header does not match persisted entry aggregate");
        }
    }

    private SessionAggregate selectSessionAggregate(Connection connection, SessionId sessionId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_SESSION_AGGREGATE)) {
            bindIdentity(statement, sessionId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw invalidData("Session entry aggregate is unavailable");
                }
                long count = rows.getLong("entry_count");
                if (rows.wasNull()) {
                    throw invalidData("Session entry aggregate count is absent");
                }
                // Sequences are positive and unique within a session. Count alone misses a moved row.
                if (rows.getLong("last_sequence") != count || rows.wasNull()) {
                    throw invalidData("Session entry sequence is not contiguous");
                }
                long payloadBytes = rows.getLong("payload_bytes");
                if (rows.wasNull()) {
                    throw invalidData("Session entry aggregate charge is absent");
                }
                if (rows.next()) {
                    throw invalidData("Duplicate session entry aggregate");
                }
                return new SessionAggregate(count, payloadBytes);
            }
        }
    }

    private List<SessionEntry> selectEntriesPage(Connection connection, SessionCursor cursor, int limit)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_ENTRIES_PAGE)) {
            // In a transaction this makes PostgreSQL JDBC fetch bounded rows instead
            // of buffering the entire page before the cumulative byte check can run.
            statement.setFetchSize(1);
            bindIdentity(statement, cursor.sessionId());
            statement.setLong(3, cursor.nextSequence());
            statement.setLong(4, cursor.snapshotVersion());
            statement.setInt(5, limit);
            try (ResultSet rows = statement.executeQuery()) {
                List<SessionEntry> entries = new ArrayList<>();
                long expectedSequence = cursor.nextSequence();
                long remainingBytes = maxSessionBytes;
                while (rows.next()) {
                    SessionEntry entry = readEntry(rows, cursor.sessionId(), remainingBytes);
                    remainingBytes -= rows.getLong("payload_bytes");
                    if (entry.sequence() != expectedSequence) {
                        throw invalidData("Session entry sequence is not contiguous at " + expectedSequence);
                    }
                    entries.add(entry);
                    expectedSequence = addExact(expectedSequence, 1);
                }
                return List.copyOf(entries);
            }
        }
    }

    private SessionEntry readEntry(ResultSet row, SessionId sessionId, long remainingBytes) throws SQLException {
        if (!SessionEntryCodec.SCHEMA.equals(row.getString("entry_schema"))) {
            throw invalidData("Persisted entry schema does not match the installed generation");
        }
        long length = row.getLong("entry_length");
        if (row.wasNull() || length < 1 || length > SessionEntryCodec.MAX_ENTRY_BYTES || length >= remainingBytes) {
            throw invalidData("Persisted entry exceeds its byte limit");
        }
        long charge = row.getLong("payload_bytes");
        if (row.wasNull() || charge != length + 1) {
            throw invalidData("Persisted entry charge does not match its bytes");
        }
        byte[] payload = row.getBytes("entry_payload");
        if (payload == null || payload.length != length) {
            throw invalidData("Persisted entry bytes do not match their length");
        }
        SessionEntry entry;
        try {
            entry = SessionEntryCodec.decode(sessionId, payload, (int) length);
        } catch (SessionEntryCodecException failure) {
            if (failure.reason() == SessionEntryCodecException.Reason.CONTENT_REPRESENTATION_UNAVAILABLE) {
                throw new PostgresSessionStoreException("session.content-representation-unavailable",
                        "Retained content representation is unavailable");
            }
            throw invalidData("Invalid persisted session entry");
        }
        long sequence = row.getLong("sequence");
        if (row.wasNull() || sequence != entry.sequence()
                || !Arrays.equals(row.getBytes("message_key"), key(entry.message().id().value()))) {
            throw invalidData("Persisted entry identity does not match its projection");
        }
        return entry;
    }

    private void insertHeader(Connection connection, SessionId sessionId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_HEADER)) {
            bindIdentity(statement, sessionId);
            statement.executeUpdate();
        }
    }

    private void insertEntries(Connection connection, SessionId sessionId, List<PreparedEntry> entries)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_ENTRY)) {
            for (PreparedEntry prepared : entries) {
                bindIdentity(statement, sessionId);
                statement.setLong(3, prepared.entry().sequence());
                statement.setBytes(4, prepared.messageKey());
                statement.setString(5, SessionEntryCodec.SCHEMA);
                statement.setBytes(6, prepared.payload());
                statement.addBatch();
            }
            int[] counts = statement.executeBatch();
            if (counts.length != entries.size()) {
                throw new SQLException("PostgreSQL did not report every insert");
            }
            for (int count : counts) {
                if (count != 1 && count != Statement.SUCCESS_NO_INFO) {
                    throw new SQLException("PostgreSQL session entry insert was not unique");
                }
            }
        }
    }

    private void updateHeader(Connection connection, SessionId sessionId, long expectedVersion, long newVersion,
            long payloadBytes) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_HEADER)) {
            statement.setLong(1, newVersion);
            statement.setLong(2, payloadBytes);
            statement.setBytes(3, namespaceKey);
            statement.setBytes(4, key(sessionId.value()));
            statement.setLong(5, expectedVersion);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("PostgreSQL session header update was not unique");
            }
        }
    }

    private void bindIdentity(PreparedStatement statement, SessionId sessionId) throws SQLException {
        statement.setBytes(1, namespaceKey);
        statement.setBytes(2, key(sessionId.value()));
    }

    private void configureTimeouts(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                SELECT set_config('statement_timeout', ?, true),
                       set_config('lock_timeout', ?, true)
                """)) {
            statement.setString(1, statementTimeoutMillis + "ms");
            statement.setString(2, lockTimeoutMillis + "ms");
            statement.execute();
        }
    }

    private List<PreparedEntry> prepareEntries(SessionId sessionId, List<SessionEntry> entries) {
        List<PreparedEntry> result = new ArrayList<>(entries.size());
        Set<MessageId> messageIds = new HashSet<>();
        long remaining = maxSessionBytes;
        for (SessionEntry entry : entries) {
            if (!messageIds.add(entry.message().id())) {
                throw rejected("session.duplicate-message-id", "Session message IDs must be unique");
            }
            if (remaining < 1) {
                throw rejected("session.too-large", "Session exceeds configured byte limit");
            }
            byte[] payload;
            try {
                payload = SessionEntryCodec.encode(sessionId, entry,
                        (int) Math.min(SessionEntryCodec.MAX_ENTRY_BYTES, remaining - 1));
                if (!entry.equals(SessionEntryCodec.decode(sessionId, payload, payload.length))) {
                    throw rejected("session.encode-rejected", "Session entry cannot be retained exactly");
                }
            } catch (SessionEntryCodecException failure) {
                if (failure.reason() == SessionEntryCodecException.Reason.ENTRY_TOO_LARGE) {
                    throw rejected("session.too-large", "Session exceeds configured byte limit");
                }
                throw rejected("session.encode-rejected", "Session entry cannot be retained exactly");
            }
            PreparedEntry prepared = new PreparedEntry(entry, key(entry.message().id().value()), payload);
            remaining -= prepared.payloadBytes();
            result.add(prepared);
        }
        return List.copyOf(result);
    }

    private long boundedPayload(long current, List<PreparedEntry> appended) {
        long result = current;
        for (PreparedEntry entry : appended) {
            result = addBounded(result, entry.payloadBytes());
        }
        return result;
    }

    private long boundedVersion(long current, int appended) {
        long result = addExact(current, appended);
        if (result > maxEntries) {
            throw rejected("session.too-many-entries", "Session exceeds configured entry limit");
        }
        return result;
    }

    private long addBounded(long current, long added) {
        long result = addExact(current, added);
        if (result > maxSessionBytes) {
            throw rejected("session.too-large", "Session exceeds configured byte limit");
        }
        return result;
    }

    private static long addExact(long current, long added) {
        try {
            return Math.addExact(current, added);
        } catch (ArithmeticException overflow) {
            throw invalidData("Persisted session size overflows long");
        }
    }

    private void validateHeader(Header header) {
        if (header.version() < 0 || header.payloadBytes() < 0) {
            throw invalidData("Session header contains a negative value");
        }
        if (header.version() > maxEntries) {
            throw invalidData("Session exceeds configured entry limit");
        }
        if (header.payloadBytes() > maxSessionBytes) {
            throw invalidData("Session exceeds configured byte limit");
        }
    }

    private static void requireVersion(long expected, long actual) {
        if (actual != expected) {
            throw new SessionConflictException("Session version differs from the expected version");
        }
    }

    private static void validateSequences(long expectedVersion, List<PreparedEntry> entries) {
        long next = expectedVersion;
        for (PreparedEntry prepared : entries) {
            next = addExact(next, 1);
            if (prepared.entry().sequence() != next) {
                throw new IllegalArgumentException("Session entry sequence must be " + next);
            }
        }
    }

    private static byte[] key(String value) {
        return ExactTextEncoding.encodeUtf16be(value, 160);
    }

    private static boolean rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
            return true;
        } catch (SQLException | RuntimeException | Error failure) {
            // This is secondary cleanup of an already failed operation.
            return false;
        }
    }

    private static boolean abortQuietly(Connection connection) {
        try {
            connection.abort(Runnable::run);
            return true;
        } catch (SQLException | RuntimeException | Error failure) {
            // Preserve the original failure without retaining private JDBC details.
            // An unconfirmed physical abort must never be followed by pool close/reset.
            return false;
        }
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (SQLException | RuntimeException | Error failure) {
            // Cleanup cannot erase a confirmed commit or expose private JDBC contents.
        }
    }

    private static PostgresSessionStoreException commitUncertain() {
        return new PostgresSessionStoreException("session.commit-uncertain",
                "Session commit could not be confirmed; read the original session before deciding");
    }

    private static PostgresSessionStoreException rollbackUncertain() {
        return new PostgresSessionStoreException("session.rollback-uncertain",
                "Could not prove that the session transaction rolled back");
    }

    private static PostgresSessionStoreException unsupportedSchema() {
        return new PostgresSessionStoreException("session.unsupported-schema", "Unsupported PostgreSQL session schema");
    }

    private static PostgresSessionStoreException storageFailure(SQLException cause) {
        if ("55P03".equals(cause.getSQLState())) {
            return new PostgresSessionStoreException("session.lock-timeout", "Session database lock timed out");
        }
        if ("57014".equals(cause.getSQLState())) {
            return new PostgresSessionStoreException("session.statement-timeout", "Session database statement timed out");
        }
        return new PostgresSessionStoreException("session.storage-failed", "Session database operation failed");
    }

    private static RuntimeException appendFailure(SQLException cause) {
        for (SQLException current = cause; current != null; current = current.getNextException()) {
            if ("23505".equals(current.getSQLState()) && current.getMessage() != null
                    && current.getMessage().contains("compileflow_agent_session_entry_message_id_uk")) {
                return rejected("session.duplicate-message-id", "Session message IDs must be unique");
            }
        }
        return storageFailure(cause);
    }

    private static RuntimeException detachedFailure(RuntimeException failure) {
        // Statement/ResultSet cleanup can attach JDBC details to an otherwise safe exception.
        if (failure instanceof PostgresSessionStoreException known) {
            return new PostgresSessionStoreException(known.code(), known.getMessage());
        }
        if (failure instanceof SessionAppendRejectedException known) {
            return rejected(known.reasonCode(), known.getMessage());
        }
        if (failure instanceof SessionConflictException) {
            return new SessionConflictException("Session version differs from the expected version");
        }
        if (failure instanceof IllegalArgumentException) {
            return new IllegalArgumentException("Invalid session operation");
        }
        return new PostgresSessionStoreException("session.storage-failed", "Session database operation failed");
    }

    private static long timeoutMillis(Duration timeout, String name) {
        Objects.requireNonNull(timeout, name);
        long millis;
        try {
            millis = timeout.toMillis();
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException(name + " is too large", overflow);
        }
        if (millis < 1 || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException(name + " must be in [1 ms, 10 minutes]");
        }
        return millis;
    }

    private static PostgresSessionStoreException invalidData(String message) {
        return new PostgresSessionStoreException("session.invalid-data", message);
    }

    private static SessionAppendRejectedException rejected(String code, String message) {
        return new SessionAppendRejectedException(code, message);
    }

    private record Header(long version, long payloadBytes) {}

    private record SessionAggregate(long entryCount, long payloadBytes) {}

    private record PreparedEntry(SessionEntry entry, byte[] messageKey, byte[] payload) {
        long payloadBytes() {
            return payload.length + 1L;
        }
    }

    @FunctionalInterface
    private interface TransactionWork<T> {
        T run(Connection connection) throws SQLException;
    }
}
