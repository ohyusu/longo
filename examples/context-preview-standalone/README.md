# Explicit tool-text previews from an independent application

English | [简体中文](README.zh.md)

Use this example to compare full tool output with a bounded head/tail preview. It keeps tasks, model, tool declarations and run budget identical while disabling or enabling `ToolTextPreviewProjector.of(1024, 0)`. The default Harness does not install this strategy. Its independent POM imports the Longo BOM; it has no repository parent, testkit, Durable, database, or desktop dependency.

Install matching artifacts from the repository root with `./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-http,:longo-client,:longo-deepseek -am install`. Run the verifier from that root with JDK 17+, Maven and Python 3.9+, using a new output directory outside the repository:

```sh
python3 scripts/verify_context_preview.py --output /absolute/new/external/directory \
  --maven /path/to/mvn --maven-repository /path/to/local/repository \
  --java /path/to/java
```

Each Direct/HTTP and OFF/ON combination reads the same synthetic document once. The real DeepSeek adapter sends actual HTTP requests to a controlled SSE peer. The peer derives answers only from the tool text it actually receives: head/tail questions must succeed, while a middle-only question must report `MISSING_MIDDLE` under preview. This records information loss, not online model quality. The peer never uses its original document fixture as a fallback answer.

The application separately reads the original tool output through `SessionHandle.outputs/content`, verifies the complete bytes and omitted middle, then verifies that revoking current READ permission rejects the same retained reference. The model has no automatic `context_read` tool. No original tool is reexecuted, and canonical output material remains unchanged.

A single explicit Memory claim accompanies the original READ. Later `withoutMemory()` Turns still inherit that history's provenance through the preview. Contributing a derived output retains the original claim; revocation makes it unusable and refuses a late derived contribution. The next request omits invalid derived history while retaining independent USER questions. This check covers preview provenance; see the [Memory example](../memory-standalone/README.md) for the broader Memory scenarios.

For every actual request the consumer saves the complete framed `ModelRequestProjection` bytes and manifest fingerprint, and the peer saves the raw HTTP body. Canonical bytes, HTTP UTF-8 bytes, tool counts, and elapsed time are separate measurements. No usage is emitted by the controlled peer; the actual adapter's usage flags must remain unreported. Token/cost savings are `NOT_MEASURED`, never inferred from characters or byte counts.

The intended default matrix is four independent executions, 24 provider requests, 4 READ calls, and 20 original Turns. It compiles with release 17; running on a newer JDK does not qualify a Java17 runtime matrix. Managed persistence, automatic retrieval, asynchronous summaries, Memory erasure, WRITE/UNKNOWN compaction, and online quality improvements are outside this consumer. Production component tests separately cover unsupported message/group forms and the canonical request hard limit.

The Direct/HTTP × OFF/ON matrix checks exact request sizes and source evidence; token savings and live model quality require separate measurements.
