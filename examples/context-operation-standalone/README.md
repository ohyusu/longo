# Local Context application

English | [简体中文](README.zh.md)

Independent application for asynchronous summary preparation and authorized retrieval through the same public Session API, using Direct or real HTTP access. The Host binds the policies, sources, model and tool; the client prepares work, queries the original receipt and explicitly selects a candidate for a future Turn.

The summary uses the original Run's logical-call and cost budgets. Completing it does not adopt it or start another Turn. The example preserves an appended suffix and verifies the original Tool result bytes. It also exercises same-key replay, revision competition, source revocation, cancellation, deadline, late usage and a real forwarding proxy that discards one accepted HTTP reply.

Run the scenario matrix and both OFF/ON comparisons against the current installed artifacts. Summary preparation has its own model overhead; reduced input size does not establish lower total cost.

## Build and run

Prerequisites: install the matching Longo modules and BOM in the selected Maven repository. From the Longo repository root run `./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-http,:longo-client,:longo-deepseek -am install`. Use JDK 17+ for compilation, a qualified runtime JDK, Maven and Python 3.9+. The formal verification used JDK 25 with Java release17; it does not establish every JDK/platform combination.

Run from this example directory, using the Maven settings/repository for those installed artifacts:

```sh
mvn -B -ntp clean package dependency:copy-dependencies -DincludeScope=runtime -Dmdep.prependGroupId=true -DoutputDirectory=target/runtime
python3 - <<'PY'
from pathlib import Path
import os
root = Path.cwd()
application = root / 'target/context-operation-application-1.0.0.jar'
jars = [application, *sorted((root / 'target/runtime').glob('*.jar'))]
assert application.is_file() and len(jars) > 1
(root / 'target/runtime-classpath.txt').write_text(os.pathsep.join(str(p.resolve()) for p in jars) + '\n')
PY
python3 run_scenario.py --java /absolute/path/to/jdk/bin/java --classpath-file target/runtime-classpath.txt --output /absolute/path/to/new-direct-run --driver direct --scenario normal
python3 run_scenario.py --java /absolute/path/to/jdk/bin/java --classpath-file target/runtime-classpath.txt --output /absolute/path/to/new-http-run --driver http --scenario normal
```

Use a new output directory for each run. The launcher accepts only exact absolute JAR paths, starts its own loopback SSE provider and Java application, and records the actual requests, responses, entrance counters, input hashes and cleanup. `--java` supplies the runtime explicitly. It performs no compilation or installation.

Scenarios: `normal`, `baseline`, `retrieval`, `retrieval-revoke`, `cas`, `cancel`, `deadline`, `budget`, `revoke-final`, `revoke-tool`, and HTTP-only `ack`. Each run uses one original READ Tool entry. Normal expects six provider entries; baseline five; retrieval/CAS/cancel/deadline/revoke-final/revoke-tool/ACK four; retrieval-revoke/budget three. Unexpected entries fail the oracle.

`normal` also reads the public source manifest, summary candidate and actual accepted model-response bytes through `LocalSessionAccess.readContent` or `SessionClient.material`, checks the digests and verifies that reads do not advance the original Session/work revisions. The model request reference is a binding fingerprint, not a content reference.

Cancel/deadline waits until the real adapter has parsed a nonterminal SSE usage report, then stops the Context work and releases the remaining network response. Original late usage must remain visible without creating a completed response. Its independent attempt-observation fingerprint changes while the Session/work revisions stay fixed.

## Compare actual request bytes

Run `baseline` and `normal` with the same driver (change `--scenario` and use a distinct new output directory for each run), then compare their retained original requests and public results:

```sh
python3 compare_off_on.py --off-peer /absolute/off/peer/evidence --on-peer /absolute/on/peer/evidence --off-result /absolute/off/result.json --on-result /absolute/on/result.json --off-canonical-row /absolute/off/evidence/final-canonical-row.json --on-canonical-row /absolute/on/evidence/final-canonical-row.json --output /absolute/new-comparison.json
```

The report separates final canonical bytes, actual HTTP UTF-8 bytes and all requests including summary overhead. A smaller final request does not imply lower total tokens or cost. The provider gives controlled responses; these scenarios establish transport and runtime behavior, not live model quality.

`ContextScenario` and the counterexamples use only public Session APIs; `ContextHostMain` contains the explicit trusted assembly. `ContextHttpMain` can consume a separately assembled Host using an exact Session endpoint and credential-file configuration. The bundled Direct/HTTP scenario launcher runs Host and client in one JVM and makes no restart, persistence or Managed qualification claim. Full automatic policies, manual editing and quality distributions remain separate acceptance work.
