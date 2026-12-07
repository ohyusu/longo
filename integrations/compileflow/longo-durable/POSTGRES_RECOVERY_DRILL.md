# PostgreSQL old-backup recovery drill

English | [简体中文](POSTGRES_RECOVERY_DRILL.zh.md)

Restoring a database restores only its local facts at backup time. External business may already have completed; old Run, old budget or empty receipt cannot authorize reexecution. Recovery, application artifact compatibility and original writer isolation belong to application/deployment layer. CF kernel continues to execute only exact native Process protocol.

## Repeatable real drill

`PostgresRestoreDrillConformanceTest#oldBackupRequiresWriterIsolationAndIndependentReceiptWatermarkBeforeRecovery` actually invokes PostgreSQL `pg_dump` and `pg_restore`, not simulated snapshots. Each run creates and cleans three dedicated databases by UUID: CF+Longo source, CF+Longo restored and independent business authority. Only databases created by this run may be isolated or deleted; do not modify database at management URL or other shared business databases.

1. Admit one Agent Run with completing Tool in the same transaction; model generates exactly one Tool call. While native Tool is RUNNING and target business has not executed, dump all CF+Longo tables, schemas and migration history.
2. Release business. Independent target commits mutation, permanent receipt and watermark in its own transaction. Source Agent/Process/Session completes, leaving both source and external authority newer than backup.
3. Close original Host, revoke original writer ability at business target, set this run's source database to `ALLOW_CONNECTIONS false` and terminate existing source connections. Verify source cannot connect and late original-writer business mutation is denied inside target transaction. Fence belongs to application, not CF schema.
4. Restore old dump into another empty database. Verify original admission unchanged, Run still incomplete, accepted prefix returns to backup time and Session not settled. Construct recovery Host without starting workers.
5. UNKNOWN or UNVERIFIABLE stays pending investigation only. Do not redispatch, create new business key or turn empty query into OPERATION_NOT_EXECUTED. Explicitly enable recovery Host only after verifying independent authority's exact scope/resource/business key/intent receipt and watermark.
6. Old RUNNING Effect enters existing native reconciliation and completes through original business result. Verify exactly one total business mutation and one model invocation, no redispatch, projection/settle/release complete, and original admission remains replayable.

Completing Tool avoids a new model call after recovery in this case. It does not prove restoring local Provider accounting records can restore actual allowance. Production recovery involving Provider calls still must check independent billing facts and reauthorize budget.

## Run

Start a dedicated PostgreSQL 17 for this test. Management role needs permission to create/delete test databases, deny new connections to test source and terminate its connections. Application and migration dependencies come from current paired builds of both repositories.

```sh
export LONGO_RECOVERY_ADMIN_URL=jdbc:postgresql://127.0.0.1:53336/postgres
export LONGO_RECOVERY_ADMIN_USER=postgres
export LONGO_RECOVERY_ADMIN_PASSWORD=''
export LONGO_POSTGRES_BIN=/opt/homebrew/opt/postgresql@17/bin
./mvnw -Pcompileflow-durable,compileflow-durable-conformance \
  -pl :longo-durable-conformance -am \
  -Dtest=PostgresRestoreDrillConformanceTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`LONGO_POSTGRES_BIN` may point to a preinstalled matching PostgreSQL tool directory. Password passes only through child-process environment, not command line or evidence files. Missing management URL causes JUnit skip; release gate must reject skip.

Each run retains `target/postgres-restore-drill/<uuid>/`:

- `old-cf-cfa.dump`: actual restored test snapshot, containing only synthetic data from this run.
- `pg_dump.log`, `pg_restore.log`: actual tool execution results.
- `evidence.json`: snapshot SHA-256, accepted prefix watermark, business watermark, isolation/fence result, UNKNOWN/UNVERIFIABLE block, dispatch/model/reconcile counts and final projection judgment.
- Surefire XML: exact test method, timing, failure and skip state.

Production drills require verifiable writer fencing, idempotency or exact outcome lookup from each real target. Without these capabilities old requests remain UNKNOWN/UNVERIFIABLE and must remain stopped for business reconciliation. This drill cannot replace managed database failover, network partition, backup encryption, cross-region recovery or long-term capacity acceptance.

## Commit acknowledgment and connection reuse

Backup drills do not replace routine commit durability. CF commit cannot flush another business or evidence database. Every transaction-owning component must establish its own commit contract before external acknowledgment. Longo model accounting, business receipts, independent evidence writes and target-only refund authority upgrade only `synchronous_commit=off` to `on` within their own transactions. local, remote_write, on and remote_apply already wait for local WAL flush, so retain their original standby wait policy. Settings apply only to the current transaction, not permanent pool defaults. Evidence writes borrowing CF admission transaction remain owned by original CF transaction; no new transaction or early commit.

Model accounting and independent evidence writes set READ COMMITTED when starting a transaction, before its first query, restoring borrowed connection's original isolation afterward. Do not move isolation setting after durability query; PostgreSQL forbids changing transaction isolation after a query.

`PostgresAccountingCommitDurabilityConformanceTest` uses real PostgreSQL and reads actual server settings before JDBC commit. It covers five initial connection values off, local, remote_write, on, remote_apply; verifies original model attempt, original intent registration before remote WRITE, original business mutation and receipt, and SQL failure rollback. Returned connection must restore initial synchronous setting, REPEATABLE READ and auto-commit. `PostgresEvidenceCommitDurabilityTest` and `TargetOnlyPostgresRefundAuthorityTest` separately verify owned commit boundaries of evidence and target business authority.

Running this regression requires explicit `LONGO_DURABLE_TEST_URL`, `LONGO_DURABLE_TEST_USER` pointing to isolated test databases and corresponding test management URL. Skips due to missing environment are not passes. These tests prove transaction settings, committed original facts and connection restoration, not power loss, synchronous standby or primary switch drills. `on` waits for synchronous standby according to deployment configuration; correct `fsync`, storage and database topology remain required. Lost commit ACK is still uncertain; query original operation rather than redispatching business WRITE after exception.

See PostgreSQL 17 [WAL configuration](https://www.postgresql.org/docs/17/runtime-config-wal.html), [SET TRANSACTION](https://www.postgresql.org/docs/17/sql-set-transaction.html) and [set_config](https://www.postgresql.org/docs/17/functions-admin.html).

## Independent capacity and fairness evidence

Existing CF regressions verify dispatch/reconcile capacity isolation, reserved claim slots, spare capacity acquisition under blocked calls, active runtime capacity plus one still completes, lease renewal batching and fairness. Along with this drill they check recovery paths under finite resources, not numerical promises for throughput, P99, RTO/RPO or completed production load testing.
