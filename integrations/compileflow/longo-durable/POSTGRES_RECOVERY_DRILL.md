# PostgreSQL old-backup recovery drill

English | [简体中文](POSTGRES_RECOVERY_DRILL.zh.md)

A database restore brings local records back to the backup time. It does not undo operations in another system. Before resuming a restored Run, isolate the original writer, resolve the original application deployment, and verify what happened in the target system. Neither an old budget nor a missing receipt grants permission to repeat an operation.

## Repeatable real drill

`PostgresRestoreDrillConformanceTest#oldBackupRequiresWriterIsolationAndIndependentReceiptWatermarkBeforeRecovery` actually invokes PostgreSQL `pg_dump` and `pg_restore`, not simulated snapshots. Each run creates and cleans three dedicated databases by UUID: CF+Longo source, CF+Longo restored and independent business authority. Only databases created by this run may be isolated or deleted; do not modify database at management URL or other shared business databases.

1. Admit a Run using a completing tool. The model makes exactly one tool call. While the Effect is RUNNING but the business operation has not executed, back up the CompileFlow and Longo schemas, tables and migration history.
2. Let the operation proceed. The independent business database commits the change, permanent receipt and watermark in one transaction. The source Run, Process and Session finish. The source and target now both contain records newer than the backup.
3. Stop the original Host. Revoke its write permission at the target, set the source database to `ALLOW_CONNECTIONS false`, and terminate its existing connections. Verify that the source cannot reconnect and that the target transaction rejects late writes from the old writer. The application owns this fencing rule.
4. Restore the backup into an empty database. Verify that the admission is unchanged, the Run remains incomplete, and the accepted prefix and unsettled Session reflect the backup. Construct the recovery Host with workers stopped.
5. Leave UNKNOWN or UNVERIFIABLE operations stopped. Do not issue another request, assign a new business key, or interpret an empty lookup as OPERATION_NOT_EXECUTED. Enable recovery only after checking the independent target's receipt against the original scope, resource, business key and intent, together with its watermark.
6. Allow CompileFlow to reconcile the original RUNNING Effect using the verified result. Check that the entire exercise contains one business change and one model call, no repeated dispatch, completed projection and Session settlement/release, and a replayable original admission.

Completing Tool avoids a new model call after recovery in this case. It does not prove restoring local Provider accounting records can restore actual allowance. Production recovery involving Provider calls still must check independent billing facts and reauthorize budget.

## Run

Start a dedicated PostgreSQL 17 for this test. Management role needs permission to create/delete test databases, deny new connections to test source and terminate its connections. Application and migration dependencies come from the [paired builds](../README.md) of both repositories. Use JDK 21 or later for those builds and the drill.

```sh
export LONGO_RECOVERY_ADMIN_URL=jdbc:postgresql://127.0.0.1:53336/postgres
export LONGO_RECOVERY_ADMIN_USER=postgres
export LONGO_RECOVERY_ADMIN_PASSWORD=''
export LONGO_POSTGRES_BIN=/absolute/path/to/postgresql-17/bin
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
