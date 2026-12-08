# Independent Local ACP application

English | [简体中文](README.zh.md)

Connect an ACP client to a standalone Local application. The independent Maven project imports the Longo BOM and uses the ACP adapter, Harness and DeepSeek. The official ACP 0.80.0 client starts a separate Host JVM and exchanges JSON-RPC over stdio. A local SSE fixture supplies model responses; no model key is needed.

From the Longo repository root, install matching source artifacts with `./mvnw -B -ntp -Pacp -pl :longo-bom,:longo-acp,:longo-harness,:longo-deepseek -am install`. Use JDK 17+ for compilation and Maven/Python 3.9+ for verification. The selected JDK must support the ACP SDK. Then run the verifier from the repository root with a new output directory outside the repository:

```sh
python3 scripts/verify_acp_application.py \
  --output /absolute/new/external/acp-consumption \
  --maven /absolute/path/to/mvn \
  --maven-repository /absolute/path/to/selected-m2 \
  --java /absolute/path/to/java
```

The ACP adapter is source-installed for this example; its dependency graph must resolve SDK 0.80.0 and `acp-json-jackson3`. The verifier copies only this example, builds its own independent JAR, records exact dependency hashes, and rejects testkit/testclasses/ACP test/JUnit, Jackson2, durable, PG and service runtime dependencies. It uses previously installed production artifacts and does not start a database.

The verifier checks 3 Sessions under one shared application owner, 9 original Turn/Run pairs, 10 real adapter requests and 2 actual READ handlers. It covers continuous common Session history, cross-Session isolation, unsupported metadata/content before provider dispatch, original-key lookup after an accepted-but-unconfirmed reply, separate repeated prompt invocations, provider and READ cancellation, close during an active prompt, original output message IDs, capacity reuse and EOF drain/child-process exit. Provider socket disconnect and Host operation-exit events are checked independently; cancelled exposed Futures are not used as exit proof.

`AcpHostMain` is an explicit finite Host example, not a generic server or permission service. It allows exactly one configured real workspace and one fixed read-policy tool. Its provider workers are bounded; the example admits at most 64 distinct Run identities for the lifetime of this Host. Stop confirmation atomically seals the original Run under the same lock as operation admission: a late admission is rejected before worker/I/O creation, while an admission that wins makes stop wait for actual exit. Seals remain until owner shutdown, are never evicted, and capacity exhaustion fails closed. Every provider attempt owns a separate actual adapter whose close verifies owned parser/deadline executor termination. Tool ownership is registered before its model result is released; actual handler exit is recorded in `finally`. An unstarted planned tool or failed adapter close remains unconfirmed, so closing can fail rather than claim success. The Host releases per-binding resources separately from the shared Harness and model workers.

The output directory contains exact commands, logs, raw provider request bodies, public result identities and hashes. The temporary credential is a mode-0600 file and is excluded from evidence archives. `result.json.passed` requires all checks and owned-process cleanup; a cleanup that requires forced process termination is a failed result.

Unsupported: Managed execution/recovery, arbitrary remote stop or rollback, persistent protocol idempotency, rich/MCP/filesystem/terminal/client-approval capabilities, ACP v2, untrusted infinite peer traffic and Java 17 runtime-matrix qualification.
