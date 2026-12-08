# Persistent audit runtime contract

English | [简体中文](PERSISTENT_AUDIT.zh.md)

Before each Provider call, `FileStepAttestor` writes the `HarnessStepSnapshot` produced by Harness to an audit file. Recovery uses the same snapshot to verify the committed record.

## Usage

```java
Path auditFile = Path.of("/var/lib/my-agent/governance.cfaudit");
try (FileStepAttestor attestor = new FileStepAttestor(auditFile, manifest)) {
    AgentHarness harness = AgentHarness.builder()
            .stepAdmissionGate(new StepAttestationAdmissionGate(
                    attestor,
                    grantedCapabilities,
                    Clock.systemUTC(),
                    ContributionIdentity.of("production-attestation", "2026-08")))
            .build();
    try (HarnessAgentRunner runner = new HarnessAgentRunner(harness, options)) {
        AgentResult result = runner.run(agent, request);
    }
}
```

The host must create the parent directory in advance and own directory permissions, disk quotas, backups and encryption at rest. One writer exclusively owns the audit file for the attestor's lifetime. A second process or attestor opening the same path fails, rather than creating two hash chains that overwrite each other.

## Commit and failure semantics

- Append the attestation of each exact Step synchronously before the model call. The attestation future succeeds only after writing completes and `FileChannel.force(true)` executes.
- Synchronous persistence is the backpressure policy; no background queue, discard policy or unbounded buffer.
- Explicit file capacity: 1 GiB by default, configurable to at most 1 TiB. Known insufficient capacity rejects before writing any bytes of that record.
- An I/O failure during append poisons the writer; all subsequent writes fail closed. The run cannot bypass this failure to dispatch Provider.
- The writer saves the opened file's filesystem identity and rechecks before every append and after fsync. POSIX path rename/replacement, deletion or conversion to a nonregular file fails closed immediately, avoiding continued writes to an old inode invisible to operators. If the filesystem provides no `fileKey`, path existence and file type are still checked, but the host cannot omit directory permissions and change control.
- The writer also records the exact byte length of its last successful commit. External truncation or append to the same inode, size changes during validation or unexpected post-append size poison it. A file lock is not a permission boundary; processes with write access can still damage content. Deployments must restrict directory and file owner/ACL.
- Opening an existing file validates version, contiguous sequence, fields, canonical base64url, exact UTF-16 code units, timestamp, SHA-256 and the entire hash chain from header to tail. Corruption, tampering or partial tail record prevents startup; no truncation repair.

A lower-level `write` may be partial, and `force` may report ENOSPC/EIO only during delayed writeback. A failed future establishes only that dispatch cannot continue, not that the record occupies zero bytes or is fully committed. After freeing space, reopen accepts only a complete verifiable chain; a partial tail still fails closed. Operators should preserve the faulted file for evidence and create a new chain by rotation, not let the application truncate automatically or treat an I/O exception as success.

Oracle's [`FileChannel.force`](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/nio/channels/FileChannel.html#force(boolean)) guarantees only local storage; network filesystem behavior is undefined. Linux [`write(2)`](https://www.man7.org/linux/man-pages/man2/write.2.html) permits partial writes and [`fsync(2)`](https://www.man7.org/linux/man-pages/man2/fsync.2.html) may still report ENOSPC/EIO. `force(true)` is thus the synchronous commit boundary the JVM can express, not a substitute for device power-loss semantics, filesystem configuration, parent directory durability, backup or cross-machine replication.

## Data boundary and default minimization

The file stores only sequence, entity type, Run/Turn ID, attestation kind, Agent contract digest, unique Harness step digest, creation time, bounded canonical metadata, previous digest and record digest.

Raw prompt, message text, Tool arguments, Tool results and structured output are not written to the audit file; they contribute only to the snapshot digest. Run/Turn IDs are reversible base64url-encoded operational identifiers, not anonymized or encrypted. Personal data placed in an ID is still persisted; use random/proxy identifiers without business secrets.

The audit file is not encrypted and does not replace key management, data classification, retention or deletion policies. Custom `StepAttestor` metadata does not automatically inherit this implementation's content minimization guarantee.

## Format, rotation and recovery

The first line is `compileflow-agent-audit<TAB>3`. Each following line is one canonical LF-terminated, tab-separated v3 record. Text fields preserve original Java UTF-16 code units individually: each code unit is encoded as two big-endian bytes, then as canonical base64url without padding. Reopening rejects odd byte length, illegal characters, padding or noncanonical encoding; no charset replacement or Unicode normalization. Chinese text, emoji, delimiters and isolated surrogates allowed by public identity types retain exact identity and are not merged by encoding replacement.

Only v3 header is accepted. v1, v2 and unknown versions fail closed, with no old-format compatibility or automatic migration. Existing files are not overwritten or rewritten. To enable a new format, archive the old chain as described below and use a new path.

The current version deliberately omits online rotation and does not introduce a general Sink/Manager SPI prematurely for one backend. Safe rotation:

1. Stop accepting new Runs, close the runner, then close the attestor.
2. Copy and verify the complete closed file and hand it to controlled archival.
3. Start a new runner with a nonexistent path.
4. Record the association between old file's final digest and new file in an external asset inventory.

Do not rename, truncate, overwrite or delete a file while the writer is running. The v3 internal hash chain detects changes that violate the retained chain and incomplete trailing records. Without an independently retained digest or signature, it cannot detect every valid-prefix truncation or a complete recomputation by an attacker. It has no cross-file signature. Archive systems should retain candidate release provenance, final digest or additional signatures.

The disk fault gate must be run explicitly. Default builds do not fill filesystems:

```bash
LONGO_AUDIT_FILESYSTEM=1 \
  sh scripts/run-persistent-audit-conformance.sh
```

The macOS script creates and mounts only a temporary 16 MiB HFS+ image. Linux/CI must provide an independent bounded mount of at most 128 MiB through `LONGO_AUDIT_VOLUME`. The probe refuses larger volumes and does not delete host directories at the end. The manually dispatched workflow uses an independent 16 MiB tmpfs and retains JSON and archive samples without a `--privileged` container.

## Explicit non-goals

- Not an external Effect journal; does not prove WRITE exactly-once.
- Cannot recover incomplete Provider streams, approvals or Tool execution.
- Not a multi-node consensus log; no concurrent writers.
- Does not replace a production Session store or OpenTelemetry observation adapter.

These boundaries avoid incorrectly combining auditability, conversation state, distributed recovery and business side effects into one state.

## Automated verification scope

- Step append, idempotent submission of the same Step, reopen validation and continued append.
- Raw request and Tool arguments not persisted by default.
- Startup fails on damaged/partial tail record.
- Capacity exhaustion writes zero record bytes.
- Exclusive lock for writer lifetime.
- Runtime path replacement rejects before writing and poisons writer; in-memory snapshot not committed.
- Same-inode truncation/external append rejects before next record due to committed byte-length mismatch.
- Closed old inode can be fully revalidated as an archive copy.
- Reject after close without first modifying in-memory snapshot.
- Harness admission gate commits one exact Step record before every model dispatch.
- Bounded filesystem verification: forced records can be fully reopened after `Runtime.halt`; SHA-256 and full chain remain identical after cross-filesystem copy of a closed file; real ENOSPC leaves current snapshot uncommitted and writer poisoned, and partial tail still rejected after space is freed; verify close and full-chain reopen after continuous `force(true)` writes.
- Linux workflow includes tmpfs ENOSPC, cross-filesystem recovery and long-sequence write gates. Results must come from actual runner execution on the current candidate. Code and workflow existence does not establish passing on all target environments.

RC still needs actual hardware/cloud-disk power-loss semantics, immutable object storage archive/retrieval, hour-scale and 24h/7d write soak. Process `halt`, HFS+/tmpfs ENOSPC and copying across local filesystems do not replace production evidence.
