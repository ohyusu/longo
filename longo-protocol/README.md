# Longo Protocol

English | [简体中文](README.zh.md)

First-party readers used by Core for strict tool-result JSON syntax, by the
Session HTTP adapter for typed command decoding, and by the Java client for
strict receipts, observations and errors. The module depends on the JDK,
`longo-api`, and Jackson Core. API values and the
single canonical byte writer remain in API; this module owns neither execution nor
command admission.

The `io.github.ohyusu.longo.protocol.json` package reads a bounded,
already framed body into an immutable raw JSON document. It preserves original
bytes, number lexemes, decoded strings, member order, and the distinction between
absent and JSON null. Version-specific interpretation follows this syntax stage.

`StrictJsonReader.read(bytes, maxBytes)` and `read(stream, maxBytes)` require an
explicit byte cap from 1 byte to 16 MiB. The stream is borrowed, consumed through
EOF or at most `maxBytes + 1` bytes, and never closed. It must contain one object;
the reader is not a multi-document stream framer. Its byte cap is not a heap or
concurrent-request budget.

The package is a coordinated first-party implementation surface, not a stable
general-purpose JSON API. Its automatic module name is
`io.github.ohyusu.longo.protocol`.

This is a required published artifact in the same release version as API and its
first-party consumers. The BOM manages that version; it does not promise independent
reader compatibility or arbitrary mixed-version combinations. Publication includes the
binary, source, Javadoc and POM even though the reader types are outside the supported
application API. Release candidates must satisfy the artifact, public API and
downstream consumer gates in the [release criteria](../docs/reference/RELEASE_CRITERIA.md).

`SelectedCommandReader.forVersion(exactVersion)` interprets command bodies
under the explicitly selected `cfa.command-intent/1` contract. Its `read(document,
context)` returns the immutable typed input together with canonical material from
one invocation of the existing API writer. The context supplies target ancestry,
actor, and optional delegation; constructing it does not authenticate them.

The reader validates the complete request before checking current carrier
capacity. A valid wire value that the current carrier cannot represent produces
`CONTENT_REPRESENTATION_UNAVAILABLE`. Read failures never prove admission or
non-admission. The complete raw request and the resulting canonical intent each
have an independent 1 MiB bound. The reader supplies no default version or version
fallback, performs no current-profile adoption or authority lookup, and leaves
transport integration to its consumers.

`StrictJsonReader.validateValue(text, maxBytes)` validates one strict JSON value of
any root kind without changing the original text or converting number lexemes.
It shares the object reader's Unicode, duplicate-key and depth rules. Core uses
this syntax check before applying a Tool's optional output schema; schema
evaluation limits remain a separate constraint.

`ContentMaterials` validates producers and reads canonical message-payload/v1,
tool-result-payload/v1, output-artifact/v1 and prepared-call-view/v1 materials
symmetrically. Reading verifies the original
byte length and digest, the complete shape and nested JSON syntax, and exact
byte equality with the sole API writer. Material validity does not confer
execution success, business authorization, or access to referenced resources.
These helpers are an unstable first-party surface, not a general content API.

Artifact descriptors retain the referenced artifact's own digest and byte length
separately from the descriptor material's identity. Prepared-call views preserve
the complete Interaction ancestry and original PreparedCall digest, and check
the declared refund target, business identity and deadlines. Their validation
does not authenticate the actual PreparedCall, Interaction or Release, or grant
approval. Reading either material performs no resource I/O.

`ProfileReaderV1` reads complete effective profiles and advertised offers. An
effective profile retains its original limits, execution and retention branches,
format lists and value digest. Reading verifies the three selected contracts;
it does not validate deployment qualification, reserve capacity or substitute
current defaults. Offers can retain unknown identifiers for display.

`ErrorEnvelopeReader` reads bounded error envelopes as unverified statements. It
checks the selected matrix for known codes and retains unknown codes as diagnostic
data. Unknown required enum values fail explicitly. Neither a successful read nor
a read failure establishes command rejection, authorizes retry or changes a
previously verified receipt. The transport client must separately verify source,
status and request context before classifying a command reply.

Profile capability combinations are specified in the [capability contract](../docs/reference/CAPABILITY_COMPOSITION.md).
