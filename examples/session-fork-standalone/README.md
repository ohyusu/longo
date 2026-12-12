# Independent Branch Local HTTP consumer

English | [简体中文](README.zh.md)

This application imports the Longo BOM without inheriting the repository parent. It creates a consumer-owned deterministic model, a real Local authority and loopback HTTP listener, then issues every command and observation through the real AgentClient. It requires no database, CF runtime, external model credentials or test framework. It uses no reflection or internal authority access.

The same-version verification program also uses internal codecs to compare original protocol bytes and export evidence. Those implementation types are not supported application APIs.

The explicit Local configuration uses `ForkLimits(3, 4096, 4096, 4194304)`. `ForkLimits.standard()` expresses a larger cross-authority envelope and exceeds the current Local implementation limits; it is not a universal runtime default.

After the same-version Longo artifacts have been installed, copy this directory outside the checkout and run from that copy (append your Maven settings/private repository options as needed):

```sh
mvn package dependency:build-classpath -Dmdep.outputFile=target/runtime.classpath
consumer_cp="$(cat target/runtime.classpath)"
java -cp "target/branch-local-http-consumer-1.0.0.jar:$consumer_cp" \
  branchconsumer.LocalForkConsumer evidence/main
java -cp "target/branch-local-http-consumer-1.0.0.jar:$consumer_cp" \
  branchconsumer.LocalForkReplayConsumer evidence/replay
```

Both mains fail with a nonzero exit when an assertion fails. A final `result.json` establishes success only after their assertions pass; inspect the retained response and receipt evidence when diagnosing failures. Use a new evidence directory per execution.

`LocalForkConsumer` verifies ten oracles: eight concurrent requests under one key admit exactly one parent receipt/target; source appends preserve the old Prefix and original replay; no execution obligations are copied; the target's next real provider call receives only selected history; changed intent conflicts under the original key; current CREATE_SESSION and READ revocation prevent new admission without consuming a key; a truncated reply after actual commit remains uncertain and is reconciled by the original key without automatic retry; and non-tail ReplaceTurn is rejected with its key absent. The scenario records four actual provider entries and fifteen FORK HTTP entries. Current permission is revoked between initial HTTP authentication and the authority call, so the check exercises current authorization rather than only initial routing permissions.

The truncation oracle deliberately replaces an accepted authority reply with malformed JSON. It proves recovery after a lost valid application reply, not TCP-disconnect or process-crash behavior. FORBIDDEN retains UNDISCLOSED admission semantics; a client must not turn it into a verified rejection. Restoring authority permits the separate absent-key check.

`LocalForkReplayConsumer` runs only the additional regression: current READ is checked before disclosure of an already accepted FORK receipt under the same key. After READ is restored, the original receipt/target remains available without a new parent revision or provider invocation.

This Local example does not qualify PostgreSQL recovery, workspace delivery, deletion safety or process-crash recovery.

## Context lineage through the installed JARs

The third entry point, branchconsumer.LocalContextLineageConsumer, uses the same independent POM and Harness, HTTP and Client dependencies. Install the current candidate artifacts in an isolated Maven repository, copy this example outside the checkout, and run:

```sh
: "${LONGO_LINEAGE_STAGE:?set the directory containing settings.xml and m2 for the installed candidate}"
mvn -B -ntp -s "$LONGO_LINEAGE_STAGE/settings.xml" \
  -Dmaven.repo.local="$LONGO_LINEAGE_STAGE/m2" \
  package dependency:build-classpath -Dmdep.outputFile=target/runtime.classpath
consumer_cp="$(cat target/runtime.classpath)"
java -cp "target/branch-local-http-consumer-1.0.0.jar:$consumer_cp" \
  branchconsumer.LocalContextLineageConsumer evidence/context-lineage
```

Use a new evidence directory. The application refuses to overwrite an existing directory. An assertion or operation failure exits nonzero and writes `failure.json`. Provider requests, HTTP command responses and the accumulated identity trace are retained on failure as well. `result.json` with `passed: true` is written only after all assertions pass and the owned resources close successfully.

The application enables Memory, Context and bounded Fork on the Local authority and sends all commands and observations through `AgentClient` and a real loopback `SessionHttpServer`. A consumer-owned deterministic model records actual provider entries. The retrieval binding reads one original document and exposes a current permission predicate. No reflection, internal Session, repository parent, test classes or new dependencies are used.

The source prepares that retrieval while its first Turn is running. A second Turn adopts the exact preparation and candidate through public `ContextUse`; the consumer verifies the provider received the source fact and that the preparation records the original adopting Turn. It then retains the public history head, commits an additional source suffix, and forks the selected earlier prefix. The target has no inherited execution obligations. Its first new provider call receives the original derived assistant message identity and the selected source inputs, excluding the later suffix.

The consumer then revokes the original document permission. The target's next accepted Turn must terminate with public reason `FAILED` and code `context.source-invalidated`, with no further provider entry or retrieval read. That expected code follows the source fence and public termination mapping in the implementation; an unrelated failure does not satisfy the oracle. The original accepted Turn receipt, source preparation and adoption, source history head and fork receipt remain observable. Explicit same-key fork replay returns the original receipt, and reopening a borrowed target handle observes the retained target history and blocked Turn.

Expected successful counts are **4 provider entries** (three source Turns and one target continuation), **1 retrieval read**, **2 FORK HTTP entries** (original admission and explicit same-key replay), and **9 total command HTTP entries**. These are deterministic correctness observations, not model-quality or latency measurements.

Evidence files include:

- `command-*.json`: original HTTP command response bodies, preserving complete public receipt identities.
- `http-commands.json`: command operation, key, response status and response-file index.
- `provider-requests.json`: actual provider entry number, execution/Turn identities and exact message identities/text.
- `context-work.json`: latest raw public preparation observation, including the original preparation and adoption facts.
- `blocked-turn.json`: latest raw public observation of the blocked Turn, including its termination reason/code.
- `trace.json`: complete source/target Session and Turn references, preparation/fork command references, observed history coordinates and counters, including partial progress on failure.
- `result.json`: successful assertions and counts; `failure.json` is the failure diagnostic instead.

This is a Local authority over HTTP consumer. Reopening a borrowed handle occurs within the same owner process. The trajectory exercises the Context-enabled fork path that calls `LocalContextLineage.freeze` and `retainedMaterials`; their internal representation remains inaccessible to the consumer. It does not establish Managed/PostgreSQL behavior, process-crash recovery, model quality or an end-to-end performance improvement. Some callable first-party types, including `CommandRef`, are still marked unstable; this example does not grant cross-version API compatibility.
