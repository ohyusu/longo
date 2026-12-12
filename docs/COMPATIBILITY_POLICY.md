# Longo compatibility policy

English | [简体中文](COMPATIBILITY_POLICY.zh.md)

The [public Java API inventory](reference/PUBLIC_API_BASELINE.txt) lists the
supported types, generic signatures, erased descriptors and constants in the
JARs declared by `scripts/release-modules.txt`. The release check generates this inventory with JDK 17 and compares it with the reviewed file. It also verifies a generated Javadoc page for each listed type, including nested types, in the corresponding Javadoc attachment.

## Public Java API

Longo assigns a support level to each public contract.

| Level | Scope | Evolution |
|---|---|---|
| Ring 0 | Agent and Kernel causal contracts | Strongest stability requirement |
| Ring 1 | Typed Harness contracts | Additive changes |
| Ring 2 | Capabilities, Governance and adapters | Versioned changes |
| Ring 3 | Product protocol, CLI loading (including `AgentApplication`) and test support | Preview |

Use documented entry points in `io.github.ohyusu.longo.api` and the official
adapters. The [API scope file](../scripts/unsupported-public-api-prefixes.txt)
identifies first-party implementation types and explicit public exceptions.
The Protocol `json` and `decode` packages are internal. The API owns canonical
wire encoding and validation. Its `api.wire` package exposes only the three
value types listed in the scope file. A published JAR may expose no supported
application types.

`SessionHttpServer` is the Ring 2 HTTP entry point. Local and Managed listeners
use the same version-one wire format and their existing Session authority.
Durable recovery and Managed execution require their respective runtimes.

Each published JAR has a stable `Automatic-Module-Name`. Within `0.x`, patch
releases preserve binary and source compatibility. An incompatible change
requires a minor-version increment and migration notes. From `1.0`, such
changes require a major release. Deprecations normally last at least one minor
release. New optional interface behavior must preserve existing implementations,
for example through a default method or a specialized interface.

## Serialized and observable contracts

- `AgentEvent.schemaVersion()` versions the event envelope. Event code meaning
  is append-only within a schema version; changing an existing meaning requires
  a new version and migration note.
- Core model.response-observed uses event schema 2 with
  contentDigestVersion=compileflow.message-content.v2 and contentSha256.
  Both fields are required to interpret the digest. Exact text code units and
  optional-field presence are part of the digest. An unknown or missing digest
  version does not establish evidence identity or permission to retry.
  textCharacters counts UTF-16 units. The event observes a returned response;
  it does not certify final-output adoption or storage commit.
- Release manifests use compileflow-agent.release/v1; execution registrations
  use cfa.execution-registration/1. Reviewed skills and Workspace operations
  are explicit policy and capability variants within those grammars.
  Unsupported version tags are rejected.
- File and PostgreSQL Session journals use compileflow-agent-session-entry/5.
  Unsupported schemas and unknown fields are rejected.
- The Session journal supports head, version-bound bounded page and fixed-size
  append receipts (SessionHead, SessionCursor, SessionPage, SessionCommit).
  Callers use SessionCursor.start(sessionId) for traversal and head for
  optimistic versioning.
- JSON Schema dialect URI is part of Tool/final-output identity. Supporting a
  new dialect is additive only when validation behavior and conformance tests
  are versioned with it.
- Agent-definition, admission-manifest and `HarnessStepSnapshot` digests are
  evidence identities, not opaque caches. Governance attests those owner
  identities rather than reconstructing a parallel Run/Turn snapshot. Any
  canonicalization change must be documented as an evidence migration.
- Error codes and `RunTermination` values are machine-consumed. Existing codes
  cannot be silently reused for a different failure boundary.

## Adapter compatibility

The supported upstream versions and limitations belong to each adapter: see [model providers](reference/PROVIDER_CONFORMANCE.md), [MCP](../integrations/longo-mcp/README.md), [ACP](../product/protocols/longo-acp/README.md), [OpenTelemetry](reference/OPENTELEMETRY.md), [PostgreSQL](reference/POSTGRES_SESSION.md) and [CompileFlow](../integrations/compileflow/README.md). A2A is not a shipped first-party adapter. An upstream protocol or SDK upgrade must preserve the owned loop, Effect and cancellation semantics in API/Core. Reject unsupported combinations instead of silently degrading.

Release qualification and consumer checks are documented in the [release guide](RELEASING.md).
