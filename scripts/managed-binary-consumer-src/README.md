# Managed binary deployment cutover

English | [简体中文](README.zh.md)

`scripts/verify_managed_binary_cutover.py` consumes two frozen Research HTTP
distributions through their original ordered JAR classpaths. It uses the existing
public Session and Management clients, the original pause consumer and the
controlled provider. It does not build or replace production artifacts.

Supply each runtime directory and its original `evidence/runtime-before.json`
manifest, a JDK with `javac`, PostgreSQL binaries, a free loopback port and a
previously nonexistent output directory:

```sh
python3 scripts/verify_managed_binary_cutover.py \
  --runtime-a "$LONGO_BINARY_RUNTIME_A" --manifest-a "$LONGO_BINARY_MANIFEST_A" \
  --runtime-b "$LONGO_BINARY_RUNTIME_B" --manifest-b "$LONGO_BINARY_MANIFEST_B" \
  --java "$LONGO_BINARY_JAVA" --postgres-bin "$LONGO_BINARY_POSTGRES_BIN" \
  --port "$LONGO_BINARY_POSTGRES_PORT" --output "$LONGO_BINARY_NEW_OUTPUT"
```

The runner checks all 41 service JARs in each manifest, real production class
differences, identical persistent profile/SQL resources and four identical
public client dependencies before starting a new, private PostgreSQL cluster.
It stops only that cluster. Original distributions and existing databases are
not modified. The private output retains generated credentials and database
files; publish only reviewed evidence, never the private directory.

The default `--mode held` scenario is:

1. The original A Release loads under A. B rejects that exact Release because
   its installed classpath differs. The source-launcher probe adds no helper
   JAR to either production classpath; an A positive control checks this.
2. A creates its original Session/Run, adopts two native holds and stops.
3. B starts on the same authority, changes new admission to B using the public
   revision/key contract and completes a new B task. The held A facts and
   dispatch counts remain unchanged.
4. Exact A restarts and completes its original Run. A public CAS restores new
   admission to A. Replaying the original promotion key returns its original
   receipt without changing the current policy.
5. A default CREATE-only operation proves new admission now selects A and the
   rollback policy. It submits no third Run. Final counts are three Sessions,
   two completed Runs and six controlled provider calls.

SQL checks join public receipts with original Session/Turn/Run, release,
registration, requirement, profile, binding, creation policy and command intent
bytes. Source/JAR hashes and process cleanup are checked after execution.

To verify routing with a runnable old requirement, add `--mode unheld-routing`
to the same command and use a new output directory. After A stops, an independent
source-launched helper uses the existing native hold provider to release the two
original causes. It checks the original authority, requirement, saved public
receipts, cause origins and native request/result replay. This is an explicit
native operator action, not a Longo RESUME; the original PAUSE receipts remain.
No engine or production classpath is added, and SQL observations perform no writes.

This mode requires A to be RUNNABLE, ACTIVE, due and unleased, with a continuation
and no remaining hold, wait, unfinished effect or review. B must complete its own
task while A's complete Run row, continuation, journal, effects and attempts stay
unchanged. These persistent checks detect successful claim followed by release;
they do not assert the absence of SELECTs, failed or rolled-back claim attempts.
Exact A then completes the original Run through a read-only public consumer,
which checks the original CREATE, SUBMIT and PAUSE receipts without sending RESUME.
The original admission rollback and CREATE-only checks still run.

Use `--mode mixed-overlap` to check concurrent execution through two explicit
HTTP endpoints. It holds each version's second model response, observes both
begun native Provider attempts in one SQL statement, and binds their effect
leases to the two owned Java PIDs. The current oracle pins the reviewed worker
identity class bytes of the fixed A/B inputs; other encodings require independent
review. This internal PID format is not a public identity contract.

A completes while B retains its original pending attempt; then B completes while
A's service remains alive. Normal lease heartbeats may change only the permitted
lease deadline/update fields. Both original receipts, five external attempts per
Run (three model, two tool) and six total Provider requests must match. This mode
uses no native holds or Longo PAUSE/RESUME, and creates two Sessions/two Runs without
the separate admission rollback scenario already covered by the other modes.

All modes are controlled PREVIEW verification scenarios, not an upgrade procedure for a production service. Held/unheld cutovers do not qualify
simultaneous workers. The mixed mode covers only the exact ordinary READ hosts,
fixed A/B bytes and compatible profile/codec used by the run. It does not qualify
`createReviewed`, LIVE, shared-ingress admission through any replica, HA,
production rolling upgrades, native WAIT, crash/UNKNOWN recovery, cross-binary
execution of an old Release or model quality. Existing strong qualification
entry points retain their mixed/unknown-worker restrictions.
