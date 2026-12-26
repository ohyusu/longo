# PostgreSQL Session runtime contract

English | [简体中文](POSTGRES_SESSION.zh.md)

> Storage contract: shared `/5` entry codec, exact BYTEA identity, and complete schema initialization with V1.

## 1. Product boundary

`longo-session-postgres` is an independent optional adapter. API/Core do not depend on a JDBC driver, connection pool, Flyway or PostgreSQL. Production code accepts only the JDK `DataSource`; the host selects HikariCP, an application server data source or another implementation. The adapter creates no threads. JDBC executes synchronously on the calling thread; nonblocking applications must schedule it at their own blocking boundary.

Each Store is permanently bound to a `namespace` at construction. The namespace must come from an authenticated tenant/application scope, not directly from request parameters. Primary key `(namespace_key, session_key)` isolates same-named Sessions by exact bytes. The host maps the command identity `(scope, sessionId)` to the corresponding journal namespace and Session.

The adapter stores transcripts and private Provider continuation without application-level encryption. Production databases must restrict runtime/migration/backup/admin access and enable organizationally required transport, disk, backup and KMS protection. Ordinary transcript exports must not inadvertently expose private continuation. Strongly isolated multitenancy should use a separate database/schema or separately qualify PostgreSQL RLS.

## 2. Current retained format

The artifact establishes the current model directly through the sole `V1__create_agent_session.sql`:

- `compileflow_agent_session_schema`: fixed generation 2 and `compileflow-agent-session-entry/5`, verified in the transaction on each operation;
- `compileflow_agent_session`: exact namespace/session BYTEA primary key, version, logical payload bytes and time;
- `compileflow_agent_session_entry`: sequence, unique message BYTEA key, entry schema and complete BYTEA payload;
- namespace/session/message keys are BOM-free UTF16BE encodings of the original constructed strings, with 2..320 even-numbered bytes and no database text conversion;
- the shared `SessionEntryCodec` preserves complete messages, tool facts, continuation, metadata and nanosecond `Instant`; internal unpaired surrogates use explicit lossless encoding;
- readback verifies that the payload's Session, sequence and message identity match the query projection;
- each `payload_bytes` is a generated column equal to `octet_length(entry_payload) + 1`, consistent with the File JSONL logical charge. It does not represent physical PostgreSQL disk usage.

V1 creates the current tables and generation marker inside a Flyway transaction. It does not convert, clear or replace old development data; current installation supports only a new schema. The migration ordinal, retained-format generation 2 and entry schema `/5` are distinct concepts. The current carrier still has narrower capacity than the target scalar domain; storage encoding support alone does not establish the complete public content domain.

## 3. Concurrency and resource model

The host supplies and manages the `DataSource`. The Store requires idle connections with `autoCommit=true` and uses its own transaction for each call. If a borrowed connection is already in manual-commit mode, the Store rejects the operation with `session.connection-state-invalid` before issuing SQL. To avoid implicitly committing an existing transaction when a handle returns to the pool, the Store calls `Connection.abort()` first. It calls `close()` only after a successful abort. If abort fails, the Store preserves the original error and does not call `close()`.

- Each `head`, `page` and `append` transaction checks the cached header against all visible rows for that Session. It compares `count(*)`, `max(sequence)` and `sum(payload_bytes)` to verify sequence continuity, version and logical size. This check uses stored metadata without fetching message bodies into Java.
- A nonempty append establishes the header with `INSERT ... ON CONFLICT DO NOTHING` and holds its `FOR UPDATE` row lock during the check and write. Writers for the same Session wait on this lock. An empty append checks the head and expected version.
- Each page uses a separate `REPEATABLE READ` transaction. The message query selects up to the requested page size plus one lookahead row through the cursor's fixed version. Later appends stay out of the returned page, but the metadata check includes them when visible in the new transaction.
- Before opening the write transaction, append checks duplicate `MessageId` values within the batch. During insertion, the database unique constraint rejects an existing `MessageId` in the same Session. Successful append returns a fixed-size `SessionCommit` without loading historical messages.
- Check entry-count limit before copying a batch. Before the write transaction, perform bounded encode/decode equivalence checks, duplicate MessageId and capacity checks for the batch. Combined quota for existing data plus the batch is checked in the same write transaction.
- Explicitly reject gaps, out-of-bounds data, duplicate MessageId, damaged retained payload or query projection mismatch.
- Defaults: 64 MiB, 100,000 entries, 30-second statement timeout and 5-second lock timeout. The connection pool owns connection acquisition timeout.

See PostgreSQL's official [INSERT](https://www.postgresql.org/docs/current/sql-insert.html) and [Explicit Locking](https://www.postgresql.org/docs/17/explicit-locking.html) for `ON CONFLICT` and row-level lock semantics.

## 4. Creation and migration ownership

The Store constructor never modifies the database automatically. The application should run a separate migration job using the fixed location in the artifact and a separate Flyway history table:

```java
Flyway.configure()
    .dataSource(dataSource)
    .locations(PostgresSessionStore.MIGRATION_LOCATION)
    .table(PostgresSessionStore.MIGRATION_HISTORY_TABLE)
    .load()
    .migrate();
```

A new installation currently executes the sole V1 migration. The runtime account needs `SELECT` on the meta table, `SELECT/INSERT/UPDATE` on the header table and `SELECT/INSERT` on the entry table. It should not have schema mutation or `clean` privileges. Current development artifacts are delivered for new installations; historical development migrations are not retained as public compatibility surfaces. Production must prohibit `clean()` and destructive down migrations. Actual data recovery still requires artifacts matching that data's schema and independent verification.

## 5. Operation and UNKNOWN recovery

```java
SessionStore sessions = new PostgresSessionStore(
    dataSource,
    authenticatedTenantId,
    64L * 1024 * 1024,
    100_000,
    Duration.ofSeconds(30),
    Duration.ofSeconds(5));

SessionHead head = sessions.head(sessionId).toCompletableFuture().join();
SessionPage first = sessions.page(
    SessionCursor.start(sessionId), 256).toCompletableFuture().join();
```

Capacity or structural errors return `SessionAppendRejectedException` when zero commit is provable. Version races return `SessionConflictException`. When `commit()` throws, return `session.commit-uncertain` and preserve uncertainty even if subsequent rollback succeeds. When precommit rollback cannot be confirmed, return `session.rollback-uncertain`. A close exception after commit has successfully returned does not change the successful result. After receiving an uncertain error:

1. Reread head using the same namespace + SessionId; use a new cursor to page if content needs verification.
2. A version advance proves only that a write occurred. Verify original batch sequence, message identity and complete entry to establish that this batch committed. If head still equals the original expectedVersion, retry with the same original batch and version; CAS handles concurrency.
3. If reload still fails, preserve UNKNOWN rather than guessing success or failure.

## 6. Current automated evidence

`PostgresSessionStoreIT` and generation 2 integration tests cover:

- round trips of all message fields, ToolCall metadata, DeepSeek private continuation and nanosecond time;
- namespace isolation;
- exactly one successful Store when two compete on the same expectedVersion;
- repeatable-read pages and cross-transaction cursors exclude concurrent append;
- append checks historical metadata without selecting prior message bodies or looking up each message key individually;
- zero partial writes for capacity, sequence or duplicate MessageId errors;
- lost commit response remains UNKNOWN and can be confirmed by rereading; close exception after commit returns preserves committed fact;
- fail closed after intentional header/entry corruption;
- continued Store usability after row-lock timeout;
- exhausted single-connection HikariCP pool fails within caller timeout; the same Store recovers after release.

`PostgresRestartRecoveryProbe`, logical backup/restore, streaming promotion and named-restore-point PITR scripts remain operational gates. They verify recovery invariants, not internal schema migration history. Each release candidate must rerun them against the current schema. Numbers from old development snapshots do not replace current evidence.

These gates do not require product installation of a VM. Developers may use local PostgreSQL; CI may use an available isolated PostgreSQL service. The product itself does not install, create or manage VMs/containers.

### Measuring the cost of a page

For a stable Session of `N` entries and page size `P`, a complete traversal aggregates `N × ceil(N / P)` matching rows. At 100,000 entries and 256 per page, 391 checks process 39.1 million matching rows. Smaller pages limit the bodies returned per call and increase the number of checks.

Run the [read-only query plans](../../scripts/explain-postgres-session.sql) from the repository root with `psql` connected to a populated V1 test database. Supply the exact keys as UTF-16BE hex without a BOM. This example uses namespace `tenant` and Session `sample`. Plans may display the keys, so use synthetic data.

```sh
psql -X -v namespace_hex=00740065006e0061006e0074 -v session_hex=00730061006d0070006c0065 \
  -f scripts/explain-postgres-session.sql
```

Repeat at different Session lengths with similar message sizes. Compare each plan's `Execution Time`, `Buffers` and actual scan rows multiplied by loops. The aggregate returns one row even when it processes the entire Session. The page returns at most 257 rows, and the plan may scan more. These measurements exclude JDBC transfer, decoding and writer contention. They set no latency threshold.

## 7. Not yet proven

- P95/P99, pool and autovacuum impact with representative production row widths, concurrency and hardware;
- managed PostgreSQL endpoint switch, old-primary fencing/failback, HA/PITR and cross-region RPO/RTO;
- 24h/7d concurrent soak, KMS/backup retention, real RBAC and incident drills;
- real schema upgrade after the first public release, since no second published schema exists yet.

The current claim can therefore be "a new installation creates the complete current schema, with real database concurrency/fault tests", not that an as-yet nonexistent upgrade chain or production HA/SLO has been proven.
