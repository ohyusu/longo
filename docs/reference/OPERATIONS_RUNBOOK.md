# Longo operations and incident response runbook

English | [简体中文](OPERATIONS_RUNBOOK.zh.md)

Production integrators must rehearse the following incident procedures in their own deployment and verify recovery results.

## 1. Operational responsibility

Longo provides an embedded runtime and an optional Managed service. The deployer owns databases, model providers, monitoring, incident response and business operations. The application must assign the following roles; one person may hold several, but none may be unowned.

| Role | Responsibility |
|---|---|
| Incident Commander | Severity, stop conditions, coordination, timeline and incident clearance |
| Runtime Owner | Agent/Event/Session/Durable diagnosis and version assessment |
| Effect Owner | External WRITE truth, idempotency keys, reconcile/compensation decisions |
| Security Owner | Credentials, data exposure, supply chain, forensics and disclosure |
| Communications Owner | User/maintainer notification, status/issue/advisory text |

Without an Effect Owner or independent access to external business truth, do not automatically recover `TOOL_OUTCOME_UNKNOWN`.

### 1.1 Enterprise incident-handling entry point

Existing Managed services borrow the original domain's operator/recovery through `ManagedAgentService.operations(...)`, mounted in existing login, gateway, resource permissions and audit systems according to the [integration and operations guide](DURABLE_OPERATIONS.md). The page provides original Run, pending work, timeline, original call inspection and original business outcome reconciliation; default Service Main does not automatically expose this management route.

Operators first verify the original execution and business resource, then query target receipts using the original-version lookup adapter. Unknown, missing, failed or conflicting lookup cannot authorize a new WRITE. Known result enters original Effect resolution; business REJECTED can correspond to Tool SUCCEEDED, and original Run CANCELLED can settle a late outcome while remaining cancelled. On lost HTTP response retain the same reconciliation request; a subsequent NOT_ATTEMPTED does not erase earlier commit uncertainty.

State viewing, original payload inspection and outcome reconciliation require separate authorization. On permission change the page clears disclosed content. Business history and model preview also pass the original resource's current disclosure gate. Temporary unreadability or stream closure does not mean Turn termination; incident judgment still references original Run, Turn, Effect and actual business receipts.

## 2. Collect necessary evidence, not excessive data

Minimum operational evidence:

- artifact version/commit, Agent ID/version and Run/Turn/ToolCall correlation ID;
- terminal `RunTermination`, event code/sequence/time;
- available model/tool/approval/run timings and bounded outcomes;
- Session namespace/version and Durable process/occurrence/effect/trigger identity;
- Provider/Tool/DB/Collector status and request IDs, storing only identifiers allowed by supplier security policy;
- configuration/manifest/attestation digest and release SBOM/provenance.

Do not routinely log prompt, completion, reasoning, Tool arguments/result, approval reason, credentials or complete request metadata for troubleshooting. Temporary logging escalation requires Incident Commander + Security Owner approval, bounded Run/time/retention, and deletion or archival to a controlled evidence store after the incident.

Event timeline, OTel trace, Session, attestation and external Effect journal are five distinct facts. Diagnostics must name which they rely on; trace success does not prove database commit.

## 3. Alert contract

These are suggested initial alert thresholds, not built-in alert rules. Calibrate them against the deployment's real baselines. An unknown external-write outcome must stop automatic writes for the affected operation or key; this is a correctness condition, not a noise threshold to increase.

| Signal | Initial condition | Severity | First action |
|---|---|---|---|
| `tool` outcome=`outcome_unknown` | Any 1 occurrence | SEV-1 | Stop automatic writes for same effect/key; query external truth; reconcile only |
| `model` outcome=`outcome_unknown` | Any 1 in 5 minutes affecting strict billing/decision | SEV-2 | Retain Provider request ID; prohibit blind retry; verify charge/response |
| `session.append-outcome-unknown` | Any 1 occurrence | SEV-2 | Pause new writes to same Session; reload/resolve version; do not guess noncommit |
| `approval` expired/interrupted | More than 3× baseline in 5 minutes | SEV-2 | Inspect identity service, Outbox/Trigger, deadline and clock |
| Run failed ratio | >5% in 5 minutes with at least 20 runs | SEV-2 | Group by termination; inspect Provider/DB/Tool dependencies |
| capacity/budget failure | >1% in 5 minutes | SEV-2 | Identify attack, configuration drift or load change before scaling |
| duplicate committed WRITE | Any 1 occurrence | SEV-0 | Immediately stop affected write path; freeze evidence; business remediation and security response |
| unknown-as-success | Any 1 occurrence | SEV-0 | Stop release/traffic; treat as Runtime correctness breach |
| telemetry sensitive-data match | Any 1 occurrence | SEV-1 | Stop exporter/access; rotate exposed credentials; determine retention and recipients |
| audit/hash/provenance validation failure | Any 1 occurrence | SEV-1 | Isolate artifact/records; prohibit release and automatic recovery |
| OSV/CodeQL Critical/High | Any unresolved | SEV-1 release blocker | Determine reachability, remediate/mitigate and publish advisory |

The optional OpenTelemetry adapter emits `longo.run.duration`, `longo.model.duration` and `longo.tool.duration`, with `longo.outcome` as the only metric attribute. Model duration measures a logical turn beginning at `model.started`. Use the physical attempt ledger to count Provider requests and cost. Tool duration covers dispatched calls only. The adapter has no independent approval duration or span. Derive approval, Session, budget and audit alerts from domain events, attestations or the application's own monitoring and security pipelines; do not introduce unbounded Run, Tool or error-code metric labels. See the [OpenTelemetry runtime contract](OPENTELEMETRY.md).

## 4. Incident severity

- **SEV-0 / Safety breach:** confirmed duplicate external write, unauthorized write, unknown-as-success, cross-tenant data confusion or tampered release artifact. Immediately stop affected capabilities and release.
- **SEV-1 / Critical uncertainty or exposure:** unknown WRITE truth, sensitive-data leak, approval forgery/replay, audit/provenance failure, exploitable Critical/High vulnerability.
- **SEV-2 / Major degradation:** widespread Provider/Session/approval failures, substantially above-baseline failure ratio/latency/capacity, without proven unauthorized or incorrect commits.
- **SEV-3 / Limited degradation:** workaround available for one tenant/configuration, without data/Effect integrity risk.

If external write or data exposure is uncertain, use the higher severity until evidence permits downgrading.

## 5. First 15 minutes

1. Create incident ID; record UTC/local start time, reporter, artifact commit/version and current state.
2. Assign Incident Commander and Effect/Security Owner.
3. Freeze automatic publication, risky Tools and retries with the same idempotency/concurrency key.
4. Preserve domain events including sequence, Run/Turn snapshot, Session version, Durable effect/trigger, external request/transaction ID, OTel trace ID and relevant SBOM/provenance.
5. Do not alter original Session/audit/journal or repair corruption in place.
6. Determine whether credentials, personal data, cross-tenant access or external WRITE are involved; rotate/revoke credentials as necessary.
7. Select the appropriate playbook below; label all assumptions as proven/unknown.

## 6. Scenario playbooks

### 6.1 Tool/Provider outcome unknown

Applications with Durable Host can use the [original business outcome reconciliation entry point](DURABLE_OPERATIONS.md) to connect current enterprise identity, original Run/business-resource permissions, original-version receipt lookup and existing audit sink to the same Longo/CF recovery chain. This entry settles verified original Tool results only. Client cannot submit actor, result or proof; unknown and conflicting outcomes do not authorize redispatch. Previously occurred business facts may be reconciled after cancellation without reopening cancelled Run. Provider model results follow their independent original-operation/billing contract, not Tool proof.

1. Locate one dispatch by Run/Turn/ToolCall/effect key without resubmission.
2. Query independently verifiable commit facts from target business system using idempotency key/provider request ID.
3. If the target proves non-execution, consult the original recovery contract, current permissions and remaining budget before permitting another attempt. A missing receipt is not that proof.
4. If the target confirms an outcome, reconcile the original operation without repeating it. A permanent rejection can also be a known result.
5. If the outcome remains unknown, keep the affected write path stopped and investigate. A timeout or exception cannot establish non-execution. Only an explicitly configured recovery contract may permit an automatic retry.

### 6.2 Duplicate/unauthorized WRITE

1. SEV-0; disable Tool/capability/Agent version.
2. Preserve policy/approval exact payload, manifest/turn snapshot, Effect journal and business records.
3. Determine whether idempotency key, concurrency, replay, approval or external system contract was violated.
4. Only Effect Owner performs compensation; Runtime does not automatically reverse the call.
5. Resume only after adding negative regression and crash-window proof.

### 6.3 Session commit/tenant uncertainty

1. Stop append to same namespace+SessionId.
2. Read the original session through its store. For PostgreSQL, use a fresh connection and a consistent snapshot; verify the current version and complete affected entries.
3. If the exact expected batch exists, recover the original commit. Retry the original batch only when a coherent read establishes that it is absent and the version still equals expectedVersion, under current authorization. If another commit advanced the version, resolve the conflict first. A local observation of disconnect before or after the commit call is not proof of the database outcome.
4. Isolate corruption or role/ID/closure anomaly without automatic truncation or skipping.
5. Inspect DataSource routing, DB role/TLS, migration version and namespace configuration.

### 6.4 Sensitive telemetry/session exposure

1. Stop affected exporter/sink and access; preserve forensic copies.
2. Identify content, Run, tenant, receiving backend and retention/backup scope.
3. Rotate every potentially exposed credential and token.
4. Determine whether allowlist was bypassed, custom adapter copied attributes or names encode personal data.
5. After remediation, run comprehensive malicious-corpus scans across span/event/metric/log/session/audit.

### 6.5 Supply-chain/release compromise

1. Suspend affected downloads/releases, verify Git tag, SHA256SUMS and SBOM. Also verify OIDC build attestation for versions requiring it under [release policy](../../SECURITY.md#development-and-release-checks).
2. Compare pinned action/dependency commit and build logs to identify first affected version.
3. Revoke release token/signing key/repository credential.
4. Publish GitHub Security Advisory stating affected/fixed versions and verifiable indicators.
5. Rebuild from trusted commit, compare artifacts and produce new provenance.

### 6.6 PostgreSQL Session schema bootstrap failure

1. Stop migration job; prevent automatic repeated execution. Current fresh installation permits complete initial V1 only; runtime never migrates database automatically.
2. Retain Flyway history, DB version, schema/constraint definitions, `pg_stat_activity`, `pg_locks` and full error.
3. If target is not empty, first verify it came from same public artifact. Never use `clean()`, manual checksum edits or blind deletion to disguise unknown database as new installation.
4. Empty isolated target may be discarded and rebuilt; targets containing data stay read-only, backed up and recovered according to data owner's decision.
5. After first public release, any schema change must add migration and independent upgrade/rollback evidence, never modify published V1. See [PostgreSQL Session runtime contract](POSTGRES_SESSION.md).

### 6.7 PostgreSQL Session backup recovery

1. Do not restore in place on original database. Create isolated target with equivalent access policy; record source commit, DB version, migration history, backup time, checksum and restore-tool version.
2. Protect backup at production-data classification using organizational KMS/access audit. Test script verifies logical format only, not encryption, retention policy or offsite replication.
3. Use controlled same-major `pg_restore --single-transaction --exit-on-error`; recreate owner/privilege explicitly at target. Discard target on any error rather than skipping failed objects.
4. Before switching traffic verify Flyway history, current named unique constraints, Session field precision and namespace isolation; perform load + append smoke via adapter; verify business-data delta after backup point as well.
5. Production drill must separately record RPO/RTO, WAL/PITR, connection switch, old-writer fencing, rollback direction and owner signoff. Repository logical backup probe supplies minimum correctness baseline only, not infrastructure evidence.

### 6.8 PostgreSQL Session failover and PITR

1. Before failover record primary flush LSN, standby receive/replay LSN, replication lag and last provable commit. Automatic election must provide equivalent evidence; healthy instance does not mean caught-up data.
2. Before any write traffic goes to new primary, fence old primary, confirm promoted timeline changed and database no longer in recovery; then verify Flyway/index, complete Session load and append using `PostgresRecoveryProbe`.
3. After endpoint/DNS/proxy switch, reload all appends in switch window under UNKNOWN contract; do not directly retry on connection error. Observe pool eviction, read-only errors, conflicts, replication slot/WAL buildup and old writer.
4. PITR starts from base backup validated by `pg_verifybackup`; prove continuous WAL from backup start to recovery target under KMS/retention policy. First restore isolated instance using explicit named target/LSN/time stop point; consider switching traffic only after verifying post-target data absent.
5. Failback uses a new base backup or verified `pg_rewind`, retaining timeline history. On any rewind failure discard target and reinitialize rather than starting potentially diverged old primary.
6. Repository physical-recovery gate proves only single-machine asynchronous standby and named-target PITR PostgreSQL/Session semantics, not managed control plane, cross-AZ/region, synchronous replication, endpoint switch or production RPO/RTO.

### 6.9 Persistent audit write/validation failure

1. Any I/O, path identity, size, hash-chain or partial-tail failure immediately stops new Runs on that runner. Do not reuse poisoned writer or delete failure evidence because Provider was not dispatched.
2. Record volume/filesystem/device, mount options, quota, free inodes/bytes, kernel/storage events, file owner/ACL, last successful sequence and failure time. File may contain correlatable IDs; protect as production data.
3. I/O failure may leave zero bytes, partial record or complete record. First make read-only copy and compute digest, then validate full chain in isolation. Application must not automatically truncate partial tail; complete tail does not imply corresponding Provider dispatch.
4. After restoring capacity/device, start new runner at nonexistent path. In external asset inventory record failed file digest, last verifiable record digest, new-chain genesis, incident ID and approver. Original file enters immutable archive.
5. Resume traffic only after disk alerts, quota/rotation, archive retrieval and chain validation recover, and bounded-volume ENOSPC/crash gate reruns. Repository `Runtime.halt` proves process crash only, not hardware/cloud-disk power loss. Local HFS+/tmpfs and cross-filesystem copy do not prove object-store immutability, KMS, retention or cross-region recovery.

### 6.10 OCI command removal/creation uncertainty

1. Any `code.command-dispatch-outcome-unknown`, `code.command-*-outcome-unknown` or unverified container removal pauses new commands for that workspace. Host Provider may stop, but do not delete workspace, artifact control directory or runtime logs.
2. Record Product Host commit, runtime absolute path/client SHA, engine/context/version, image digest, platform, workspace digest, Run/Turn/ToolCall and incident ID. Provider credentials must not enter diagnostic commands.
3. List only containers with exact label `io.github.ohyusu.longo.boundary=command`; verify creation time, image digest, mounts and state individually by unique `longo-<uuid>` name. Do not run global `system prune` or delete unrelated containers.
4. Preserve inspection/log evidence and the original execution-domain record. Use the product's original recovery path with its pinned engine connection and exact container ID; see [execution reliability](EXECUTION_RELIABILITY.md). If start may have been issued, obtain the engine exit receipt before non-force removal and verify exact-ID absence. Do not use force removal or an empty name lookup to manufacture cleanup evidence. Keep UNKNOWN when any original boundary cannot be verified; the container-platform owner repairs the control plane.
5. Label sweep after host crash is not current product automatic recovery. Resume unattended commands only after actual engine/malicious-repo reproduction, no Provider credential leak verification, regression coverage and confirmed absence of same-label remnants.

## 7. Recovery and closure criteria

Before recovery satisfy all:

- Target systems and independent evidence establish external Effect, Session and data exposure state, not speculation.
- Root cause and triggers reproducible; fix includes negative test or fault injection.
- All affected credentials/approval tokens/artifacts rotated, revoked or isolated.
- Backlog, Outbox, Trigger, Session conflicts and exporter queue handled safely.
- Alerts recovered for at least one observation window.
- Incident Commander, Runtime Owner and Effect/Security Owner sign off together.

Within 5 business days of closure produce blameless review: timeline, impact, detection gaps, root cause, why existing invariants/tests did not prevent it, remediation owner/deadline, CVE/advisory need and documentation/compatibility changes.

## 8. Release support targets

These are community maintenance and future release targets, not a commercial support commitment. Current security reporting and supported development scope follow [the security policy](../../SECURITY.md):

- Private vulnerability report: acknowledge within 3 business days, initial triage within 7 business days.
- Confirmed Critical: target fix or explicit mitigation within 7 days; High: 30 days.
- For the future supported release line, the intended ordinary-fix scope is the latest minor; define the actual supported versions and security backport policy before the first 1.0 RC.
- Each RC must complete TM-04, TM-05, TM-06, TM-09, TM-10 and TM-17 tabletop.
- Deployments without on-call owner, alert recipient and data-retention policy do not satisfy 1.0 production gate.

Use the application's existing monitoring, incident management and protected audit storage. Assign an accountable owner to each recovery decision.
