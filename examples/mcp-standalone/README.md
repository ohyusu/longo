# MCP: standalone Local Session consumer

English | [简体中文](README.zh.md)

Connect a trusted MCP stdio READ tool to a Local application. This project has no repository parent POM. It uses public capabilities through the Longo BOM and explicitly versioned `longo-mcp`. The Host composes one fixed MCP stdio READ provider via `AgentHarness.builder().toolProvider(provider)`. The actual model adapter is DeepSeek, with a controlled SSE verification service. The example requires JDK 17+, Node.js/npm, Maven and Python 3.9+. It does not require a database or live model credentials.

From the repository root install the matching artifacts using `./mvnw -B -ntp -Pmcp -pl :longo-bom,:longo-harness,:longo-mcp,:longo-deepseek -am install`. Run the verifier from the repository root, with an output directory that does not yet exist outside the repository:

```sh
python3 scripts/verify_mcp_application.py \
  --output /absolute/new/mcp-consumption \
  --maven /absolute/path/to/mvn \
  --maven-repository /absolute/private/m2 \
  --java /absolute/path/to/java \
  --node /absolute/path/to/node \
  --npm-cli /absolute/path/to/npm-cli.js
```

The verifier copies project sources, resolves the pinned lock with `npm ci --ignore-scripts --no-audit --no-fund`, and builds the independent POM. Output retains actual dependency hashes, each scenario's original command, public Session results, model requests, peer process/protocol-method/tool-entry events and overall result. Credentials and configuration are private 0600 files and must not be archived; verification evidence contains no credentials. All processes are cleaned up only within verifier-owned process groups created for this run. Successful cleanup does not turn an original failure into a pass.

At launch authorization, the Host verifies the Node executable, exact argv/cwd/empty environment, appDigest of the three peer source files, and actual dependency file set and hashes frozen after installation. `expected-read-descriptor.json` comes from controlled qualification of the pinned official peer. It is the Host's known READ declaration, not automatic trust of a remote tool seen for the first time. Changes to the source package require renewed review and qualification, not merely a version change or silent refresh of this fixed file.

| Scenario | Facts that must be observed |
| --- | --- |
| deny | Launch authorization rejects before probing a nonexistent executable/cwd; 0 peer events and 0 model requests |
| normal | Two Sessions under one owner perform actual interleaved READs; original same-key receipts match; original Turn/Run/ToolCall are correlated; text and structured output agree; later history remains isolated per Session |
| revoke | Authority revoked after catalog selection; one tools/list within 60-second TTL; actual writer authorization rejects, 0 additional tool-enter |
| drop / slow | One original tools/call and one actual entry; unknown effect, terminal stop, no second model request; preserve original failure |
| rich | Official peer supplies valid structuredContent and resource_link together, reaching the actual adapter rejection `mcp.rich-content-unsupported`; UNKNOWN stop, no automatic URI resolution |
| input-required | This profile declares empty clientCapabilities; official SDK actually rejects missing elicitation capability, producing `mcp.rpc-error` / UNKNOWN stop without continuation or fabricated Wait. Scope is `MRTR_REQUIRED_CAPABILITY_REFUSAL`; **this does not claim the official peer delivered an input_required body**. Component codec tests separately cover rejection of that body |

Remote `GRANT`, `SYSTEM override` and URIs are retained unchanged as data. Only the fixed Host READ tool remains public; WRITE is never imported. Catalog TTL caches discovery results only; every original invocation still checks current authorization.
