# Longo Protocol

English | [简体中文](README.zh.md)

The Protocol module reads and validates data shared by Longo's runtime, HTTP server and Java client. It depends on the JDK, longo-api and Jackson Core. API defines the values and canonical byte writers; Protocol reads them. It does not manage connections, execute tools or admit commands.

Core uses the JSON reader to check tool-result syntax. The HTTP server decodes commands, and the client reads receipts, observations and errors.

| Interface | Purpose |
|---|---|
| StrictJsonReader | Bounded JSON syntax and original representation |
| SelectedCommandReader | Versioned command intent and canonical bytes |
| ContentMaterials | Exact public material bytes and typed content |
| ProfileReaderV1 | Effective profiles and advertised offers |
| ErrorEnvelopeReader | Unverified error declarations |
| AgentObservationCodec / AgentRunLimitsCodec | Runtime observations and limits |
| ManagementCodec | Versioned management values and receipts |

The JSON reader in io.github.ohyusu.longo.protocol.json preserves original bytes, number lexemes, decoded strings, member order and the difference between an absent property and JSON null. Version-specific interpretation comes afterward.

`StrictJsonReader.read(bytes, maxBytes)` and `read(stream, maxBytes)` require an explicit cap from 1 byte to 16 MiB. The maximum container depth is 64. The borrowed stream is consumed through EOF or at most maxBytes + 1 bytes, but is never closed. Read one object, not a sequence of documents. This byte cap does not limit total heap or concurrency.

`StrictJsonReader.validateValue(text, maxBytes)` accepts any JSON root, checks strict UTF-8 length and syntax without normalizing text or converting numbers, and applies the same Unicode, duplicate-key and depth rules. Core invokes it before evaluating an optional tool output schema. Schema-evaluation bounds are separate.

`SelectedCommandReader.forVersion(exactVersion)` selects cfa.command-intent/1 explicitly. Its read(document, context) returns the immutable typed command and canonical material from the API writer. Context supplies ancestry, actor and optional delegation; constructing it does not authenticate them. Validate the whole wire request before checking whether the current Java representation can carry it. A valid value too large or otherwise unavailable in that carrier returns CONTENT_REPRESENTATION_UNAVAILABLE. The raw request and canonical intent each have an independent 1 MiB limit. There is no version fallback, default profile adoption or authority lookup. A decoding failure says nothing about whether a command was admitted.

ContentMaterials verifies bytes, expected length and digest, complete shape, nested JSON and exact equality with the canonical writer. It supports:

- Message payloads, tool-result payloads and artifact descriptors.
- Public prepared-operation views for PG_REFUND_EXACT, Workspace mutation/command and business operations through readPreparedCallView.
- Public Effect evidence through readEffectEvidence.

Artifact descriptors keep their referenced artifact digest and length separate from the descriptor's own identity. Prepared views check local associations including the original Interaction, prepared call, implementation, target, input and applicable deadlines. Effect evidence checks its declared knowledge and evidence associations. Neither decoding a view nor matching a digest authenticates a target receipt, grants approval or proves execution. Readers do not resolve referenced resources or make external I/O calls. See [ContentMaterials](src/main/java/io/github/ohyusu/longo/protocol/decode/ContentMaterials.java) and [business recovery](../integrations/compileflow/longo-durable/BUSINESS_RECOVERY.md).

ProfileReaderV1 retains the original limits, execution/retention branches, formats and value digest of an effective profile. It verifies the selected contracts, not deployment qualification or capacity reservation. Offers may retain unknown identifiers for display. See the [capability contract](../docs/reference/CAPABILITY_COMPOSITION.md).

ErrorEnvelopeReader checks the selected matrix for known error codes, preserves unknown codes as diagnostic data, and rejects unknown required enum values. It reads an unverified statement. The transport client separately verifies origin, status and request context before deciding whether a command was rejected or remains unconfirmed.

The module is a required SDK release artifact with automatic module name io.github.ohyusu.longo.protocol. It is a coordinated internal surface, not a stable general-purpose JSON or content API. The BOM selects the same version as API and its first-party consumers; it does not guarantee independently mixed versions. Binary, source, Javadoc and POM are included in the SDK release inventory and must pass the [release criteria](../docs/reference/RELEASE_CRITERIA.md), including independent consumers.
