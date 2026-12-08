# Independent Local Session consumer

English | [简体中文](README.zh.md)

This small application imports the Longo BOM without inheriting the repository parent. It uses one consumer-owned model and read Tool with the actual Harness. It requires no CF compiler/runtime, Managed service, JDBC, database, external model credential or test library.

For a first multi-turn application, start with the [two-turn embedded quickstart](https://github.com/ohyusu/longo/blob/main/examples/longo-example-harness/README.md). It creates one Session and waits for each Turn before submitting the next. This package then exercises the same public contract from independently built Direct and HTTP consumers; the [Research example](https://github.com/ohyusu/longo/blob/main/examples/managed-application-standalone/README.md) shows how to supply your own READ business code. The controlled consumers establish their stated protocol and lifecycle behavior, not first-time integration cost or real model task quality.

Use JDK 17+, Maven and Python 3.9+. From the Longo repository root, install the matching artifacts and BOM with `./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-http,:longo-client -am install`. Run the verifier from that root. The output must be a new directory outside the checkout; its parent must already exist. Use the same Maven repository and settings as for the source install:

```sh
python3 scripts/verify_local_package.py --output /absolute/new/local-consumer \
  --maven mvn -- -s /absolute/settings.xml -Dmaven.repo.local=/absolute/private-m2
```

The script copies only this small consumer source tree into the new directory, builds it there, and produces `runtime/` containing its JAR and precise runtime dependencies. It never copies the repository, JDK or Managed package. `direct.classpath` excludes HTTP/client as well as database, CF and test artifacts; `http.classpath` additionally includes only the existing HTTP/client modules. Protocol remains in the Direct closure because Core uses its strict JSON reader for offline Tool schema validation; this is not an HTTP transport dependency. Nonempty JAR manifest `Class-Path` entries are rejected, including folded entries. Both run with an explicit ordered JAR classpath, not workspace classes or a wildcard. File fingerprints and actual command/outputs are retained in `evidence/`.

Run the resulting package without Maven or a checkout:

```sh
/absolute/new/local-consumer/runtime/bin/local-direct
/absolute/new/local-consumer/runtime/bin/local-http
/absolute/new/local-consumer/runtime/bin/local-resources
/absolute/new/local-consumer/runtime/bin/local-continuous-direct
/absolute/new/local-consumer/runtime/bin/local-continuous-http
```

The `local-direct` and `local-http` entry points execute the same `SessionScenario` through the public Session and content contracts. This is a same-version verification consumer: its receipt comparison, wire encoding and evidence export also use first-party implementation types. Those verification helpers are not supported application APIs. Its controlled provider holds the first real call while another Session uses the same provider. It exercises eight concurrent same-key CREATE and SUBMIT requests, conflicting intent, handle detach/re-attach, typed resource input and metadata, exact committed history, queued cancellation before any provider/tool call, close-new-work/seal, original receipt replay, fixed pages and typed outputs. The HTTP entrypoint starts a loopback `SessionHttpServer.localV1` and uses the actual `AgentClient`; it does not replace the Session authority.

The shared Direct/HTTP scenario requires two Sessions, five admitted Turns (three completed, one cancelled before dispatch, and one provider failure after provisional stream events), seven actual provider calls and three actual read Tool calls. Streamed text and even a complete streamed Tool proposal never become adopted output or dispatch authority. A fixed page read before adoption remains empty after the authoritative response commits; a failed stream contributes no Tool call or adopted output. Each driver verifies original receipt bytes internally; the verifier compares semantic results and content digests across drivers while excluding random identities and timestamps. Failure is nonzero and is never converted to a skip. The small scenario polls every 500 ms and remains subject to the declared fixed-cut capacity; it does not grant long-session observation qualification.

Fixed pages are not truncated to satisfy client limits: a complete page that exceeds the item limit reports `ReadFailure.Reason.ITEM_LIMIT`, independently of `BYTE_LIMIT`. Increase the applicable receive limit and read the original cursor again; a failed read does not advance it.

The separate `local-continuous-direct` and `local-continuous-http` processes run the same sustained observation scenario: two Sessions, 41 completed Turns, 82 model calls and 41 actual Tool entries, with two observers performing 160 concurrent reads. Thirty-two explicit snapshots fill the owner budget; snapshot 33 is rejected while ordinary Turn reads continue. Old output/effect/snapshot pages remain byte-identical after control progress and UNKNOWN becomes APPLIED in a new cut. Each process saves its actual fixed-page evidence in `continuous-evidence.json`. This bounded scenario uses the original 300-second token lifetime; it does not establish indefinite history retention or cross-process recovery.

`SessionHandle.close()` is detach, not physical Session resource closure. The separate `local-resources` process exercises the original public `AgentSession` owner lifecycle and observes actual owned threads; it does not treat handle detach as resource cleanup. This package does not claim arbitrary non-cooperative handler termination, process-restart recovery, live streaming transport or Managed equivalence, or production deployment qualification. Owner resource cleanup remains with `HarnessAgent.close()`. The controlled model demonstrates invocation and protocol behavior, not real model task quality.

## Named Local capability assembly

Use `HarnessAgent.of(definition, harness)` for the basic embedded owner. Select optional capabilities by name when needed:

```java
try (HarnessAgent owner = HarnessAgent.builder(definition, harness)
        .maxSessionUpdates(2)
        .maxSessionPauseCauses(2)
        .build()) {
    int remainingSessions = owner.remainingSessionCapacity();
    // Create typed Sessions through owner.sessionAccess().
}
```

The builder reuses the existing `ChildSessionOptions`, `MemoryOptions`, `ContextOptions` and fork limits. Only selected capabilities are enabled. Definitions, models, tools, child targets and explicit host executors remain borrowed; the owner retains its own Session identities and receipts.

## Local lifetime budgets and ownership

The shared `SessionAccess.createSession(...)` entry uses these current Local bounds. Read the accepted receipt's `effectiveProfile` for the actual Session rather than substituting client-side defaults.

| Bound | Current Local value | What consumes it |
|---|---|---|
| Sessions per `HarnessAgent` owner | 64 over the owner's lifetime | Each admitted Session retains its owner slot, including after Session closure |
| Accepted Turns per Session | Default and upper bound 128; CREATE may request less | Each new accepted SUBMIT, including Turns later cancelled or failed; an exact same-key replay returns the original receipt |
| Queued Turns per Session | Default 32, bounded by the selected total Turn limit; CREATE may request less | Currently queued Turns, separately from the cumulative accepted-Turn count |
| Input per SUBMIT | Default and upper bound 262,144 bytes; CREATE may request less | Canonical encoded user input and metadata, not provider tokens or total HTTP wire bytes |
| Retained input per Session | 16,777,216 bytes | Cumulative accepted canonical input; terminal settlement does not reset it |

The implementation is in [LocalSessionAccess.creationPlan](https://github.com/ohyusu/longo/blob/main/longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/LocalSessionAccess.java), [LocalProfiles](https://github.com/ohyusu/longo/blob/main/longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/LocalProfiles.java) and [AgentSession.submit](https://github.com/ohyusu/longo/blob/main/longo-harness/src/main/java/io/github/ohyusu/longo/harness/session/AgentSession.java). The lower-level `HarnessAgent.openSession(int)` entry permits 1–1024 retained Turns; that separate bound does not increase the shared Session API's CREATE offer.

Per-Turn `RunLimits` govern that Turn's execution independently of these Session totals. A Turn captures the configuration present at its original SUBMIT; without optional Session updates it uses `RunLimits.defaults()`. Later updates affect subsequent admissions. Optional update and USER pause allowances are also cumulative, independently selected capabilities; completing a Turn or releasing a pause cause does not refill them.

`remainingSessionCapacity()` is an observation, not a reservation. Closing a borrowed handle only detaches it. `closeNewWork` and `sealCommands` are explicit Session controls, and a cancellation receipt does not prove physical stop or roll back an applied effect. Closing an `AgentSession` retains its receipts and consumes the same owner slot. Closing `HarnessAgent` ends that Local authority and closes its owned Session runners; it reports zero remaining capacity and does not close borrowed models, tools or explicit host executors. The application closes those resources through their own owners. A new Harness owner has a new authority identity; it cannot recover the old owner's Sessions or command keys. Cross-process recovery requires the separately configured Managed runtime.

The `local-resources` consumer checks capacity before admission, after two admissions, after Session closure and after owner closure, together with original receipts and actual thread ownership. The 41-Turn continuous consumer above remains within its declared bounds. Neither establishes an unbounded Session or a way to recycle old identities by creating another owner.

## Explicit pause consumer

After installing matching API, Protocol, Core, Harness, HTTP and Client artifacts, run only the pause scenario:

```sh
python3 scripts/verify_local_package.py --pause-only --output /absolute/new/local-pause \
  --maven mvn -- -o -s /absolute/settings.xml -Dmaven.repo.local=/absolute/private-m2
/absolute/new/local-pause/runtime/bin/local-pause-direct
/absolute/new/local-pause/runtime/bin/local-pause-http
```

`PauseMain` explicitly selects `SESSION_UPDATES` and `TURN_PAUSE`, with two update slots and two cumulative pause causes. Both modes use the same public `SessionAccess`/`SessionHandle` scenario and a consumer-owned held read Tool: eight concurrent requests share one original PAUSE receipt; two causes gate ordinary progress independently; the admitted Tool settles while the remaining cause keeps the next provider call paused; detach and close-new-work do not release that cause; releasing it completes exactly two provider calls and one Tool call. Old PAUSE/RESUME bytes remain recoverable after terminal settlement. The HTTP mode additionally revokes current RESUME permission before recovering an old key and restores it before proceeding. Its extra transport authorization assertion is excluded from the shared semantic comparison.

`--pause-only` does not rerun the unrelated standard, resource-owner or continuous-observation scenarios. It still builds the same external POM and exact JAR runtime; Direct excludes the HTTP/Client JARs. This is bounded Local consumption, not CF/Managed native pause qualification, process-restart persistence or physical interruption of an admitted handler.
