# Independent diagnostic recording and offline replay

English | [简体中文](README.zh.md)

This standalone application depends on Longo Core and the optional `longo-diagnostics` Host adapter, with versions supplied by the Longo BOM. It executes a real controlled model → READ Tool → invalid-schema response chain, exports a payload-free diagnosis and an explicitly sensitive local replay file, then verifies the original two pure reductions in another JVM. It does not assess model quality, replay an entire Run, reauthorize work or execute recorded Tools.

The same-version verification program uses an internal material encoder to write its evidence report. That encoder is not a supported application API.

This example records the Core loop; Managed Durable recording, model quality, full Run/control/target replay and authenticated provenance remain outside its scope.

Install the current BOM and Diagnostics reactor closure from the Longo checkout:

```sh
./mvnw -pl :longo-bom,:longo-diagnostics -am install
```

Copy this example directory outside the Longo checkout and build the copy using the installed BOM, Core and Diagnostics artifacts. Use a fresh copy to avoid stale dependencies:

```sh
mvn package dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=target/lib
```

Create an exact ordered classpath list containing `target/diagnostic-replay-consumer-1.0.0.jar` followed by the dependency JARs in `target/lib`, one absolute path per line. All inputs must be actual JARs. Use the same list and JDK for recording and replay; class directories, missing original JARs, changed JDK bytes and unclosed runtime identity refuse sensitive replay. No download or current-Host fallback occurs.

Specify a new directory under an existing parent. The verifier resolves the parent to its real path and creates the directory with mode `0700`, without reusing or overwriting any existing output.

```sh
python3 /absolute/checkout/scripts/verify_diagnostic_package.py \
  --java /absolute/jdk/bin/java \
  --classpath-file /absolute/runtime/classpath.txt \
  --output /absolute/existing-parent/new-evidence-directory
```

Use JDK 17+ and Python 3.9+. The verifier launches separate recording, replay and wrong-digest JVMs, using `io.github.ohyusu.longo.diagnostics.OfflineReplayMain` for replay. It checks real provider/Tool entry counts, redaction, matching original reduction decisions and the negative invocation's refusal, and records exact JAR hashes before/after. It does not build the repository, start a database or access a provider network.

`share.json` contains only fixed diagnostic fields and enum classifications. `sensitive.json` contains original user/model/Tool content, schemas and opaque provider continuation; it is created as a new `0600` file in a private directory. Do not share it as a redacted report. The separate export digest establishes byte integrity, not authenticity against a malicious source. A missing capture segment is an explicit refusal, not permission to rerun work.

For an application that needs local replay, explicitly create `LocalDiagnostics.recording(AgentDiagnostics.Limits.defaults())`, pass it through `AgentRunnerOptions.builder().diagnostics(recording)`, and export the original result's `runId` through `LocalDiagnostics.share(recording, runId, path)` or `LocalDiagnostics.sensitiveReplay(recording, runId, path)`. This Host factory measures runtime identity before Runner binding. Unavailable or oversized identity still permits sharing and refuses sensitive replay.

Core-only `AgentDiagnostics.recording(limits)` performs no filesystem/classpath/JDK measurement and carries no runtime identity. Its explicit `recording(limits, runtimeIdentity)` overload deep-copies supplied Host facts within 64 KiB and the shared recording byte budget; those facts grant no authentication or authorization. Default Runner options do not record. A Host-owned recorder may be shared by independent Runners. Sealed recordings retain encoded material until explicitly discarded; capture-only message references are released at completion. Timing/fatal JVM failure equivalence is not promised.

The replay checks provider reduction and schema failures. It is distinct from event subscription replay and does not reconstruct transport, Tool admission or target business authority.
