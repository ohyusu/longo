# Provider conformance gates

English | [简体中文](PROVIDER_CONFORMANCE.zh.md)

This page lists requests, responses and stream events supported by each model adapter, and how to run offline replay and live verification.

DeepSeek Chat Completions and the blocking/streaming entry points of Spring AI derive `AgentMessage.id()` from run and model turn. Read `ModelResponse.providerResponseId()` when correlating server logs. Two requests may return the same server ID. A changing ID within one stream remains response inconsistency; tool results continue matching by `ToolCallId`.

## Supported content and final delivery

Distinguish **request forms that Longo adapters can represent losslessly** from **network qualification already achieved by a specific Provider/model**. This table describes current adapter contracts, not a promise that all models, MIME types or regions of a vendor support the inputs. Resource descriptors do not read files or download URIs; external references are handled by the actual Provider according to its protocol.

| Content or capability | Native OpenAI Responses | Spring AI ChatModel bridge | Current DeepSeek adapter |
|---|---|---|---|
| USER / CONTEXT text | Supported | Supported | Supported |
| USER / CONTEXT embedded resources and URI references | Images map to image, others to file; qualify model/MIME over network separately | Map to Media; verify specific ChatModel/Provider capability separately | Reject before request |
| Order of text and resources | Preserve ordered parts | Preserve input order using Spring AI 2.1 MessagePart; qualify actual model/MIME separately | Reject resources before request |
| Provider-private resource IDs | Accept OpenAI identity only; no cross-Provider reuse | Generic bridge cannot prove ownership; reject before request | Reject before request |
| Resources in Tool result | Retain resources, text and optional structured JSON | Text Tool-output protocol carries no resources; reject before request | Text Tool-output protocol carries no resources; reject before request |
| Plain-text Tool result with structured JSON | Retain ordered parts and JSON | Retain existing JSON-first projection; original payload unchanged | Retain existing JSON-first projection; original payload unchanged |
| Native structured output | Mappable; model must support | Explicit capability declaration and options losslessly expressing schema required | Not provided by current adapter |
| AgentResult final answer | All three paths follow Longo final admission contract: text + optional structured output | Same | Same |

Ordered parts and structured JSON in Tool payload are parallel facts. Spring AI and DeepSeek always apply existing `requireTextOnly()` validation before choosing JSON projection; presence of JSON cannot silently discard resources. To expose images/files in Tool results to a model, choose an adapter path able to represent them or have Harness explicitly produce an authorized content projection. Adapters do not download, transcode or guess a textual substitute.

`ModelCapabilities` currently provides fast compatibility checks for tool calling and structured output, not a comprehensive media capability catalog. Media qualification follows actual mappings and Provider conformance above. Resource-bearing input/history does not automatically expand `AgentResult` final delivery; file/image delivery additionally needs product resource ownership, authorization and consumer contract.

### Validity immediately before actual dispatch

Completed request mapping does not mean the call has started. Spring AI Host executor may queue BLOCKING requests; options preparation can also consume time or observe cancellation. The adapter therefore checks cancellation, absolute deadline and URI reference expiry under the same rule both before mapping and immediately before entering `ChatModel.call/stream`. Expiry or cancellation while queued prevents Provider entry without rerunning optionsFactory.

Unsupported content or expired references remain local `KNOWN_FAILURE`; cancellation or run deadline observed before dispatch retains `AgentCancellationException`. Once Provider is entered, exceptions follow existing conservative classification. Cancellation exception alone cannot establish remote nonexecution; valid returned facts are not overwritten by later expiry. Adapter does not retry automatically.

Deterministic regressions use controlled executor, internal Clock and actual ChatModel entry counts to check queue crossing deadline, resource expiry, cancellation during options preparation, post-dispatch exceptions and original response returned after deadline. DeepSeek resource + JSON negative case uses local HTTP endpoint to verify zero requests. Native OpenAI resource positive mappings remain verified by existing corpus.

## Two layers of evidence

### Recorded protocol gate

Default `mvn verify` covers both native OpenAI Responses adapter and Spring AI 2.1 real OpenAI/Anthropic `ChatModel` ecosystem bridge boundaries. They connect to local `MockWebServer` to replay raw HTTP JSON/SSE. Adapters are not mocked; only network endpoints are pinned, so SDK parsing and adapter mapping can be reproduced reliably.

Current corpus covers:

- Native OpenAI Responses request puts exact model/options, strict Tool schema, structured output, `parallel_tool_calls=false` and `store=true` on the wire.
- Native Tool continuation retains stable `call_id` and persists Provider output message, function/custom ToolCall and encrypted reasoning items. Recovery statelessly replays those output items and subsequent Tool outputs without depending on Provider-side storage.
- Native response/failure retains explicit Provider-reported `0/0` usage. Missing Tool ID, 5xx and disconnect after dispatch fail closed as `UNKNOWN`, with SDK retry 0. Unknown options reject before dispatch.
- Native Responses streaming projects bounded text/Tool observations by output item/index. Stable call ID and Tool ordinal are not guessed from strings. Only complete Response aggregated from completed/incomplete/failed terminal event can commit; preterminal EOF remains `UNKNOWN`. An explicitly incomplete or unrecognized output-item status prevents adoption even if the outer response is complete. Observed tool identity, type and arguments must agree with the terminal response, and a complete argument snapshot cannot overwrite existing observations. New events after the terminal response are rejected.
- Spring AI's OpenAI bridge preserves blocking text/image/text order on the wire; local assistant metadata such as reasoningContent never becomes outbound reasoning.
- OpenAI blocking tool call: response ID, ToolCall ID/name/arguments, finish reason, token usage and outbound tool definition.
- OpenAI blocking parallel ToolCall: both complete call IDs, arguments and wire order retained; outbound request explicitly enables `parallel_tool_calls`.
- Anthropic blocking thinking + text + `tool_use`: hidden reasoning excluded from application content; ToolCall identity, usage and stop reason retained.
- OpenAI streaming text: ordered delta, terminal usage, response ID and `include_usage`.
- OpenAI streaming multiple ToolCalls: actual SDK parses `tool_calls[].index/id/function`; Spring aggregates fragmented arguments per call; the generic bridge retains both call IDs, arguments and first-appearance order. With scoped private replay enabled, final ToolCalls follow the provider indices to match the replayed order.
- OpenAI same-chunk parallel deltas and interleaved call fragments: Spring AI 2.1 merges by tool index; recorded HTTP tests preserve IDs, arguments, order and one request.
- Anthropic streaming thinking and text: isolate thinking/signature, emit visible text and merge message start/delta usage. Spring AI 2.1 already includes uncached, cache-read and cache-write tokens in total input; Product does not add them again. Missing cache fields remain unreported.
- Anthropic streaming multiple `tool_use` blocks: both content-block IDs, arguments and order retained.
- Scoped continuation: recorded two-turn HTTP/SSE fixtures reconstruct Anthropic blocking/streaming thinking/signature and GLM-compatible Chat Completions reasoning_content with a newly created adapter. Inconsistent tool data and unsupported private payloads are rejected; replay cannot cross protocol, provider, model or route scope. Ordinary final replies retain no private continuation. Live model qualification remains separate.
- OpenAI streaming Tool arguments exceeding 1 MiB: rejected by adapter after actual SDK and Spring buffer; no committable response. Adapter unit tests separately prove repeated argument fragments are not heuristically deduplicated and same ID with different name fails closed.
- Spring AI bridge: OpenAI 429, Anthropic 503 and OpenAI disconnect after dispatch each make one HTTP request with SDK retry disabled and retain `MODEL_OUTCOME_UNKNOWN`.
- Native OpenAI Responses: blocking and streaming HTTP 429 return `KNOWN_FAILURE` with `OPENAI_HTTP_429`; HTTP 503 returns `UNKNOWN` with `OPENAI_HTTP_503`. Both preserve the server's minimum retry delay. Tests also verify that a borrowed client with retries enabled retains its configuration while the adapter dispatches only one request.
- OpenAI/Anthropic SSE EOF before termination event: even if SDK treats EOF as normal Flux completion, adapter requires actual finish reason, not successful synthesis from partial content.
- OpenAI streaming missing usage: Spring AI synthesized `DefaultUsage(0,0)` is not Provider evidence; `inputTokensReported/outputTokensReported` remain false.
- Predispatch cancellation produces zero Provider calls; STREAMING cancellation disposes upstream subscription; BLOCKING cancellation interrupts actual executor task.
- Product Host's JDK 17 native direct-SSE gate keeps `deepseek` separate identity/key namespace, sends `thinking.type=enabled`, `reasoning_effort=max`, serial tools and usage. Requires `text/event-stream`; strict UTF-8 handles one-byte fragments, CRLF/LF, 16 MiB line/event, 64 MiB aggregation limit and unique `[DONE]`. Assembles ToolCall by index, separates reasoning from visible text, precisely returns private `reasoning_content` in second request, verifies Bearer credential not in JSON body; separately tests invalid UTF-8, missing stream terminator, 429 and continuation when tool turn omits reasoning.
- OpenAI native Product pack and Anthropic Spring bridge pack are separate; actual `ServiceLoader` regressions prove discoverability, stable identity and no implicit mutual installation. Main product build rejects both SDK class sets; Terminal and Host both reject selection of uninstalled pack.
- Packaging test executes `read_file` through local SSE endpoint, submits tool result, forks and resumes session. Checks private tool-turn continuation available after restart; credentials and final-turn reasoning are not written to Session.

Spring AI 2.1 ordered MessagePart preserves text and image order in USER/CONTEXT input. Local message metadata is not passed to ChatModel, preventing local reasoning attributes from becoming provider protocol data. The OpenAI ChunkMerger passes recorded same-chunk and interleaved-call tests.

Indexed ToolCallPart partials produce observations only; a matching complete part is required for a terminal tool call. Complete arguments cannot conflict with observed fragments or be appended twice. A complete TextPart snapshot adds only the unobserved suffix; final text is assembled in index order. An index cannot be reused for another part type, and indexed and unindexed text cannot be mixed. After terminal evidence, new content (including private reasoning) is rejected; a usage-only trailer is allowed. Legacy unindexed fragments follow the existing compatibility rules.

The generic bridge sends portable text and tool calls by default. To retain private continuation, explicitly configure `continuationScope(protocol, providerId, modelId, routeIdentity)` with a verified wire family (`OPENAI_CHAT_COMPLETIONS` or `ANTHROPIC_MESSAGES`), exact provider and model, and a nonsecret route identity. The Zhipu and Anthropic packs bind their protocol, configured model and endpoint. Hosts needing account or tenant separation must include its nonsecret identity in routeIdentity. Other scopes receive only portable history.

Tool turns in the same scope retain bounded, versioned private continuation data. Text and tool IDs, names and arguments must agree before ordered parts are restored. Only verified ordinary Chat Completions reasoning and Anthropic signed/redacted thinking are currently supported; unknown opaque payloads, part properties and partial fragments cannot become terminal results. Ordinary final replies retain no private reasoning.

The common `ProviderContinuation` ownership includes provider, protocol, exact model selector and optional `routeFingerprint`. The fingerprint is a SHA-256 digest of a nonsecret route identity, never credentials. New scoped records include it in Session and observation codecs, request identity and capacity accounting. Older unscoped records retain their exact decoding, re-encoding and request identity without acquiring new authority. Older strict readers are not guaranteed to read the new field.

Private continuation ownership and physical-attempt identity are separate contracts. `AgentModel.executionScope()` binds known nonsecret execution configuration, including the endpoint and fixed adapter settings, to original calls, Harness Steps and Durable bindings. A different route cannot adopt an old Run/Turn accounting outcome even when the request has no continuation. Decorators and detached evidence readers preserve the same scope. Borrowed models without a qualified route are instance-scoped; unscoped application models retain their original identity and require correct logical model binding by the host. A new scope cannot invent ownership of old accounting evidence.

For Spring AI, a route alone permits private continuation after reconstruction.
It leaves model-call accounting tied to the original adapter instance. To
recover an old accounting result, declare the same route and the same
`executionSettings` identity for the borrowed model's configuration. For a qualified binding the default options factory snapshots portable chat defaults and includes their digest separately. The host must maintain the identity of SDK-specific defaults, transport settings and custom factories/classifiers; Longo does not introspect arbitrary borrowed clients. A change to the output ceiling or an explicitly identified SDK timeout creates a new accounting scope.

Native DeepSeek binds its normalized actual HTTP endpoint. The first-party OpenAI pack explicitly configures the endpoint and `continuationScope(baseUrl)`. A borrowed SDK adapter without scope permits private continuation only within that instance. Exact recovery across reconstruction requires a trusted nonsecret route identity.

OpenAI sends portable history on scope mismatch; the direct DeepSeek adapter rejects a mismatched continuation. DeepSeek Product Host projects away mismatched ordinary-answer private state. For tool turns it retains portable calls and results plus a distinct local `deepseek.reasoning-content-withheld/1` marker, sending an empty reasoning field. It neither fabricates reasoning nor changes the original Session. This fallback is not exact continuation; the real provider may reject a request that lacks original reasoning. Existing Spring AI private envelopes can be read with their original exact route hash; new ones also retain the common field. First-party endpoint fingerprints do not establish account or tenant isolation, and must not be derived from keys or guessed account identity. The host maintains the Durable binding's endpoint and account contract.

Core has no Spring AI or SDK serialization dependency. Enable parallel proposals only for verified request forms on the actual model. Re-run fixtures and independently verify live behavior after upgrades. Native OpenAI Responses remains separate; Spring OpenAI supplies compatibility evidence, not a mandatory product dependency. Local tool concurrency is governed independently.

First-party OpenAI, Zhipu and Anthropic packs disable SDK retries and redirects and restrict the request body to one write, preventing transparent replay such as HTTP 503 with Retry-After: 0. Anthropic uses a controlled official SDK transport; Spring AI provides protocol mapping. Real HTTP fixtures verify request counts for 302, 307 and 503, not remote nonexecution. A borrowed OpenAI SDK client or ChatModel must be explicitly declared `singlePhysicalAttemptGuaranteed()` after the host verifies the entire call chain; otherwise strict accounted dispatch is rejected before sending. Longo's retry policy determines whether another physical request may start.

| Adapter | HTTP responses classified as `KNOWN_FAILURE` | Other failures |
|---|---|---|
| Native OpenAI Responses | 400, 401, 403, 404, 422, 429 | Other HTTP failures are `UNKNOWN` |
| DeepSeek | 400, 401, 402, 403, 404, 422, 429 | Other HTTP failures are `UNKNOWN` |
| Generic Spring AI bridge | Uses the configured failure classifier | By default, unclassified failures after dispatch are `UNKNOWN` |

The native adapters retain stable HTTP error codes. OpenAI reads `Retry-After` (seconds or HTTP date) and `Retry-After-Ms`, selecting the longest valid minimum when several values are present. DeepSeek retains the received HTTP status and `Retry-After` even if reading the error body fails. A delay is evidence, not retry permission: OpenAI HTTP 503 remains unknown even when it includes a delay. Neither adapter exposes the raw error body in its public diagnostic message.

`ModelFailureKind` describes whether a failed call's outcome is known. `ModelResponseStatus.INCOMPLETE` describes a returned terminal response limited by the output or context budget. Use the stable adapter `errorCode`, not exception-message matching, for host decisions such as retry or compaction. Add a provider-neutral typed cause only when at least two different adapters need the same runtime decision. See [model attempt accounting](../guides/model-attempt-accounting.md) for budgeted retry and recovery.

### Live provider gate

The `live-providers` Maven profile and explicitly dispatched GitHub workflow run 8 integration tests and 9 Provider requests. Default offline verification does not call live models. Run the online tests only after confirming that the calls fit within an existing free Provider quota: one text and one forced ToolCall each for native OpenAI Responses, Spring OpenAI bridge and Anthropic bridge; one DeepSeek thinking text and one two-request thinking ToolCall → private continuation return → final text loop. OpenAI uses native `tool_choice=required` and disables parallel ToolCall. DeepSeek offers one tool and asks for one invocation in the prompt. Its final request offers no tools. Both requests omit `tool_choice` and `parallel_tool_calls`. The live loop checks the model chose the tool and supplied a nonempty private continuation. A final answer retains any returned reasoning in private state, separate from visible output. If DeepSeek returns complete ToolCall but explicitly omits `reasoning_content`, adapter preserves that fact as separate `deepseek.reasoning-content-omitted/1` continuation and replays empty field in tool-result turn, without fabricating reasoning, automatic retry or conflating omitted and normal continuation. Anthropic specifies sole tool and `disable_parallel_tool_use=true`, not depending on probability of model following prompt. Missing any key makes its test explicitly fail, never skip as pass. Workflow does not short-circuit with shell preflight before Maven but always enters the 8 ITs, so missing key, Provider rejection, broken protocol and assertion failure are judged by the same test entry; Failsafe XML/text reports saved even on job failure.

Provider ITs call model adapters directly, not Managed service, using JDK 17+. Here `managed-product` selects product test modules; this verification floor does not change JDK 21+ requirement for actual Managed Host and Desktop source entry:

```bash
OPENAI_API_KEY=... \
DEEPSEEK_API_KEY=... \
ANTHROPIC_API_KEY=... \
./mvnw -B -ntp \
  -pl :longo-openai,:longo-spring-ai,:longo-product-host -am \
  -Pmanaged-product,live-providers verify
```

Override default models with `LONGO_OPENAI_MODEL`, `LONGO_DEEPSEEK_MODEL` and `LONGO_ANTHROPIC_MODEL`. Repository DeepSeek live profile defaults to `deepseek-flash`; actual model availability, alias routing and account permission still require current Provider verification. For DeepSeek-only verification, inject credentials from controlled secret manager and explicitly authorize three paid requests:

```bash
LONGO_ALLOW_PAID_DEEPSEEK_LIVE_TEST=true \
DEEPSEEK_API_KEY=... \
JAVA_HOME=/absolute/path/to/jdk-17-or-newer \
sh scripts/verify-live-deepseek-conformance.sh
```

Paid entry compiles only dependency chain and executes selected Provider IT. It explicitly skips Spotless and ordinary unit tests so zero-cost source gate does not couple to three live requests. Full Reactor, formatting and ordinary tests must independently pass their own gates. Paid script defaults to `deepseek-flash` and accepts explicitly selected `deepseek-v4-flash` and `deepseek-v4-pro`. Failsafe report must retain exactly two secret-free boundary evidence entries for selected model. Each contains elapsed, input/cache/output/reasoning tokens and stream event count, not key, prompt, reasoning content or response body.

Both text and ToolCall gates now verify input/output token facts through Product Provider-neutral usage normalizer, requiring official DeepSeek response's complete `prompt_cache_hit_tokens` / `prompt_cache_miss_tokens` split. Hit count may be 0 because remote caching is best-effort, but missing field cannot masquerade as cache miss. ToolCall gate additionally requires unique nonempty call ID, exact tool name, Provider-scoped private continuation, second request accepting tool result and producing final marker, and reasoning progress events leaking no content. When Provider returns no cost, retain `costReported=false` rather than fabricating zero.

Product may separately generate `ProductCostQuote`, explicitly labeled catalog estimate rather than Provider-reported cost. Quote consumes only Provider-normalized usage and `ProductModelPricingProfile` for exact model binding. When cache read/write prices differ and corresponding usage split is unreported, retain `estimatedCostComplete=false`. Each complete quote freezes currency, catalog revision and official source; later price changes must not recalculate history. Custom endpoint, unknown model or unknown price never uses official catalog. Capability belongs to Product Host, not Runtime/Harness. Provider adapter normalizes usage only; new models supply profile and conformance evidence. Model catalog retains adopted official price source, revision and time-period rules; recheck [official DeepSeek models and pricing](https://api-docs.deepseek.com/quick_start/pricing/) before updating. Pinned repository catalog is not a realtime price service and cannot cover custom endpoint billing.

Same Product telemetry chain freezes model capability profile: `contextWindowTokens`, `contextWindowMode` and `promptCacheMode`. UI uses only most recent settled Provider-reported input tokens to calculate recent request / model window, never Run cumulative tokens masquerading as context occupancy or browser estimates driving compaction. Unknown window remains 0/UNKNOWN. If profile changes within a Run, Projection must reject rather than blend usage of different model bindings into one curve. Context admission and bounded Tool-result projection stay at Java Product Host/Harness boundary. Renderer expresses only facts supplied by Java Authority.

Each IT uses JUnit report entries for applicable provider/model, boundary type, elapsed time, token, stream/reasoning counts and cache-read split, response ID, finish reason and ToolCall count. Workflow preserves raw Failsafe reports on both success and failure, without API key, prompt or Tool arguments.

## Status judgment

- Recorded tests pass: current pinned protocol corpus compatible with actual SDK stack.
- Live tests pass: candidate compatible with actual service, credentials and model at that time.
- Neither proves coverage of every model, region, rate limit or Provider failure window.

Qualification matrix records actual recorded scope passed by current candidate, retaining live network verification as independent external gate. Candidate still must execute live gates above by Provider/model and add account/region/model rate-limit and latency distribution, long-response memory curve, OpenAI single-chunk multi-delta/interleaved-call matrix and corpus replay after SDK/protocol upgrade. Oversized arguments and repeated content are included in local real SDK/adapter gate, but process RSS bound before third-party buffer formation requires independent soak.
