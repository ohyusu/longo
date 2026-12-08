# Explicit Local Memory from an independent application

English | [简体中文](README.zh.md)

Use explicitly selected Memory claims in a Local application, through either direct Java calls or the Local HTTP client. Its POM imports the Longo BOM and has no repository parent, testkit, CF Durable, database, or product desktop dependency. Source Memory is enabled by the Host; every Turn selects exact required claim versions. `withoutMemory()` adds no explicit recall and does not clear the provenance of selected conversation history.

From the repository root, install matching artifacts with `./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-http,:longo-client,:longo-deepseek -am install`. Use JDK 17+, Maven and Python 3.9+; run the verifier from the root with a new output directory outside the repository:

```sh
python3 scripts/verify_memory.py --output /absolute/new/external/directory \
  --maven /path/to/mvn --maven-repository /path/to/local/repository \
  --java /path/to/java
```

The verifier packages this independent POM using installed artifacts, then runs the same scenarios through Direct and HTTP access. The real DeepSeek adapter talks to a bounded local SSE peer. The peer checks the complete canonical claim and source material in actual requests, original user inputs, system instructions, tools, and complete prior tool-call/result groups. It records every request attempt before any assertion, including an unexpected retry or continuation.

The scenarios establish two Sessions sharing one explicit owner scope; original command receipt replay/read-back; separate preference and planned-project assertions; real selection and a READ tool; `P → A → NONE-with-history → B → OutputSource(B)` with inherited provenance; an explicit corrected claim revision and new Turn; transitive invalidation, late derived-write refusal, independent source survival, and retained original output bytes. Current USE, CONTRIBUTE, and REVOKE permissions and another owner's isolation are exercised separately.

For each of an old tool-call response and an old final response, the peer first receives the actual request, holds its response, and waits for the original source-revocation receipt. It then returns that original response. The original Run must fail with `memory.source-invalidated`, without a new tool invocation or public final output. The same Session subsequently receives an explicitly submitted new Turn selecting a new valid revision and must complete; the old failed Turn stays failed. Original USER messages remain usable as conversation facts even when their separate Memory use is revoked. This is not erasure of history or recall of bytes already sent remotely.

The intended complete matrix is 19 provider requests and one READ call per driver. Public consumer JSON is supporting evidence, not synthetic JUnit. The fixture compiles with Java release 17; an execution on a newer JDK does not qualify a Java 17 runtime matrix. Each result qualifies only the exact source and runtime artifacts recorded by that invocation. Managed recovery, cross-JVM persistence, automatic memory extraction/promotion, vector retrieval, online model quality, and exhaustive lifecycle/capacity qualification are outside this consumer.

Cross-owner Memory propagation through child Sessions is not supported in this package. Nested child Memory selection and known parent Memory dependencies are refused before child-work admission; a Memory-enabled target discovered by the asynchronous worker fails before child CREATE while preserving the already accepted parent receipt. Ordinary child Sessions without Memory dependencies retain their existing contract.
