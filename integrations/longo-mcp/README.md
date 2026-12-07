# MCP Client / Local READ

English | [简体中文](README.zh.md)

`longo-mcp` connects an application-owned local MCP server to the existing `ToolProvider`. It implements the modern **2026-07-28 stdio client**. There is no MCP Session or initialization handshake; the application continues to use the common Longo Session/Turn/Run APIs.

This opt-in module implements a bounded Local READ profile, not complete MCP qualification. Its public boundary requires current authorization, first-write cancellation, finite capacity, no automatic replay and confirmed local cleanup. The independent consumer uses the pinned official TypeScript server declared in its fixture as an interoperability peer; it is not a production sidecar.

The profile is evaluated through the independent public consumer and controlled official MCP peer. It does not qualify Managed WRITE execution or production deployment.

## Host assembly

Create an exact `McpServerSpec` and an application-owned `McpAccessPolicy`, then open `McpToolProvider` and pass it to `AgentHarness.builder().toolProvider(provider)`. The Harness borrows the provider. Close the Session owner before closing the MCP provider.

- `authorizeStart` is the first external operation. It must authorize the exact absolute executable, argv, cwd, environment, and immutable server application/package digest. Check actual resolved package files as well as the entry script; a declared SDK version is insufficient. No probe, dependency installation or subprocess occurs when authorization rejects. The adapter uses direct argv, clears inherited environment, and never invokes a shell or npm installer itself.
- `localToolName` selects only Host-known READ tools for this Step. Pin the expected remote name, input/output schema and descriptor digest to a qualified application package. A remote `readOnlyHint`, description, TTL or `cacheScope` cannot grant READ authority. Empty selection hides a tool. Returned tool instances freeze this Step's binding.
- `authorizeCall` checks current permission using the **original** `ToolInvocation`. It runs on the writer immediately before dispatch, even when the directory is cached. Implement it as a bounded thread-safe Host check; it is not a network authorization protocol or a new permission ledger.
- The provider `ContributionIdentity` belongs to the Host runtime. Change its revision or Host generation when executable/policy semantics change. Per-call current permission remains separately checked.

The standalone example demonstrates these checks, fixed package integrity, one owner with two Sessions, and a real adapter with controlled SSE. It does not measure online model quality.

## Protocol and outcome contract

Discovery must confirm 2026-07-28 and Tools support. Every request carries its fixed version, client identity and empty client capabilities. No legacy fallback, automatic reconnect or replay is performed. JSON-RPC request IDs are bounded connection correlation IDs; they are never business idempotency keys.

The adapter atomically orders NEW versus DISPATCHED/CANCELLED immediately before the first possible write. NEW cancellation winning means zero request bytes. A partial write, response loss, interrupted wait or internal timeout after dispatch produces UNKNOWN/STOP. Original completed responses win over a later cancellation/deadline. Cancellation sends a notification for the original ID; sending it does not prove remote work exited or that a sibling was cancelled.

Normal `complete` results preserve ordered text and optional object `structuredContent`. Remote control-like text and URI strings remain data. Ordinary text-only `isError` results are known failure feedback; the model may respond to that explicit feedback. The current public Tool result algebra cannot preserve structured JSON on failure: `isError` with structured content is explicitly unsupported/UNKNOWN/STOP, not silently truncated.

MRTR `input_required`, Tasks and rich/resource result parts are explicitly unsupported/UNKNOWN/STOP when received after dispatch. No input response, automatic URI fetch, synthetic Wait, WRITE binding or retry is created. Empty client capabilities also lets conforming servers refuse an interaction requiring capabilities this client does not implement. A server-to-client JSON-RPC request fails the connection; this client never sends a JSON-RPC response.

The module's I/O request budget starts at handler acceptance, including its owned queue. The common Kernel remains the authority for a Run's cancellation, deadline and termination. Existing Run cancellation, RunStop and unexpected-exception semantics are unchanged by this package. Its Tool timeout contract preserves uncertainty and stops automatic continuation when an admitted handler has no authoritative result; the corresponding cross-layer regression is part of this delivery, not an extra grace-period assumption.

## Bounds and ownership

The first profile deliberately fixes these finite limits:

| Resource | Bound |
| --- | --- |
| Adapter workers / waiting tasks | 4 / 32 |
| Live wire requests | 32, including the optional subscription |
| Outbound queue | 64 entries, with 32 cancellation slots reserved |
| Request IDs | 4096 over one connection lifetime; never reused |
| One UTF-8 JSONL frame | 1 MiB, depth 64, duplicate fields rejected |
| One complete catalogue | 128 tools / 32 pages / 4 MiB |
| Directory TTL | absent means no cache; capped at 60 seconds |
| Process stdout / stderr lifetime budgets | 64 MiB / 1 MiB |
| Request / close duration limits | at most 5 minutes / 30 seconds |

These limits count local owned work and protocol exchanges, not remote executing handlers. TTL and scoped `listChanged` affect the next Step only. A failed refresh never returns expired data. All pages validate before any catalogue is published. Cache state stays inside one exact launch/policy instance.

Normal close seals admission, settles unresolved exchanges honestly, signals stdin EOF through the owned writer, and waits inside one close budget. It escalates to terminating only its owned process if needed. Success requires actual process exit and writer/stdout/stderr/adapter-worker termination. A failed close reports `mcp.close-unconfirmed`; retrying close may finish the same owner. A cancelled future, queued cancellation message or dead process alone is insufficient evidence of complete local cleanup. Process exit never proves remote or business rollback.

Out of scope: MCP Server export, HTTP/OAuth, multitenant credentials, Resources/Prompts authority APIs, legacy compatibility, Roots/Sampling/Logging, WRITE/Managed, Tasks and durable MRTR recovery.
