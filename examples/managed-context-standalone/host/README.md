# Standalone controlled Host

English | [简体中文](README.zh.md)

This is the application side of the Managed Context HTTP example. Application uses public `ManagedApplications.prepareContext` to generate the original Release, opens original bundle and binds Retrieval sources through existing trusted `RegisteredManagedExecutionHost`, then starts actual CF workers, PG authority and HTTP service. It references no conformance/testkit or test publisher and grants no production, model quality or full recovery qualification.

Assembly uses artifact identity of the JAR containing ManagedServiceMain and retains runtime dependencies matching original bundle. Do not replace service identity with the example Host's own JAR.

## Build

Use JDK 21+, Maven and Python 3.9+. From the Longo repository root, [build the paired CompileFlow dependencies](../../../integrations/compileflow/README.md), keep the same Maven repository selected, and install the matching client and service artifacts with `./mvnw -B -ntp -Pcompileflow-durable -pl :longo-bom,:longo-client,:longo-service -am install`. Build this Host directory and its parent client directory separately using their independent POMs (use a fresh copy or clean previous build outputs):

```sh
mvn -B package dependency:copy-dependencies -DoutputDirectory=target/runtime
```

Each classpath file must contain one line of explicit ordered absolute JAR paths joined with current system path separator: application JAR first, then sorted `target/runtime/*.jar`. No source/target/classes, wildcard, testkit, JUnit or internal test classes. Runner retains SHA256 binding of dependency JARs and actual installed artifacts. `OrderedRuntimeArtifacts` still checks actual complete JAR content against original bundle.

## Original data and gates

Actual `AgentModel.generate` in `ContextApplicationFactory` sends original model requests over HTTP. `tools/context_model_peer.py` retains received raw bytes, checks unique original SYSTEM, full committed message suffix and original USER order/identity/text. Adoption Turn must have one CONTEXT after SYSTEM with content containing `RETRIEVED_FACT: retention=30 days`. First two Turns must have no implicit CONTEXT.

When original provider request enters, peer creates `origin-entered` and waits only for original `origin-release`. When original source reader actually enters, Host writes `source-query-1.json` and `source-entered` and waits only for original `source-release`. Four counters in `probe.json` come from actual provider, Tool, source and ranker entry points. Peer neither changes counts nor creates source entry facts for Host. Gate not released within original deadline fails; do not extend budget automatically.

Model peer returns fixed test responses; this trajectory verifies fact propagation and execution contract, not live model effectiveness.

## Run with a dedicated PostgreSQL database

`tools/run_independent.py` does not create or stop PostgreSQL. Before running, create a dedicated local database prefixed `longo_context_`, log in as the same-named owner, and store password in a permission-0600 file. Program runs existing explicit migration entry, prepare, first Host and client exercise in sequence. After all original Turns settle, send SIGTERM only to the first owned Host and confirm that PID's resource-closure evidence and exit. Start second Host with identical Host configuration, database, keys, materials and release bundle; second Client JVM performs read-only verify. Recovery repeats neither migration nor prepare; peer remains original process. It does not retry failures, change command keys, overwrite old evidence directories or hide failures by releasing gates.

Run the following driver from this Host directory. Its configuration has only these fields; use absolute paths throughout:

```json
{
  "schema": "example.context-independent-run/1",
  "java": "/absolute/jdk/bin/java",
  "hostClasspathFile": "/absolute/host-classpath.txt",
  "clientClasspathFile": "/absolute/client-classpath.txt",
  "jdbcUrl": "jdbc:postgresql://127.0.0.1:54321/longo_context_example",
  "jdbcUser": "longo_context_example",
  "jdbcPasswordFile": "/absolute/owned-password"
}
```

```sh
python3 tools/run_independent.py /absolute/run-config.json /absolute/new-evidence
```

Program generates Client configuration from each Host's actual `READY http://127.0.0.1:port` original root URI. Post-restart configuration changes only `sessionBaseUri`; original `commandPrefix`, actor, policy and credential file stay unchanged. Retain original Client configuration file. `profile-template.json` is an exact copy of public service's `managed-read/read-profile.value.json`. Host explicitly adds existing Session/Turn controls, `TURN_PUBLICATION` and `CONTEXT` capabilities, and declares `RETRIEVAL` policy `lookup`. Original profile still declares controlled development and unassessed production qualification.

Original evidence includes independent PIDs of both Hosts, start/stop logs, actual startedAt/closedAt markers per PID, complete JAR hashes, original requests/responses and peer validation, original Client receipts/observations, source query and restart recovery results. HTTP exercise, original Host stop, Host restart and recovery verify each have distinct stage outcomes. Retain and compare raw probe bytes before stop, after stop, after restart, after verify and after final stop; also compare hashes of original bundle, keys, configuration and Client evidence before/after restart. Success additionally requires confirmed resource closure of both Hosts, no peer failure, no Turn fault in either Host log and stable input hash. PG runner separately exports original database journal and checks no fault; absence from logs alone cannot establish a fault-free original journal.

Consumers must confirm both script exit code `0` and parseable `result.json` in the same new evidence directory with `passed` strictly `true`. This runner emits no JUnit; terminal text or result file alone cannot replace the combined criterion of exit state and result file. Missing result or read/write failure cannot report pass.

Bounded cleanup under repeated interruption covers registered long-lived direct children `peer`, `host` and `host-restart`. Each shares its original 30-second normal-stop deadline and following 10-second forced-exit deadline; interruption does not renew them. Synchronous install/prepare/exercise/verify commands remain managed by `subprocess.run`. This cleanup evidence does not establish that every JVM or unknown descendant was reaped.

On failure retain original database, bundle, commands and all original evidence; locate earliest failed boundary first. Cleanup timeout is separately recorded as not passed. Forced process exit is not orderly resource closure.
