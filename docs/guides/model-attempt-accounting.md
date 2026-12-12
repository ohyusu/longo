# Model call accounting

English | [简体中文](model-attempt-accounting.zh.md)

## Choose a cost policy

By default, `RunLimits.maxCost` checks usage reported by the model adapter. It does not guarantee a monetary limit before a request is sent, and Longo does not infer prices or upper bounds from character counts or token estimates.

Use `AccountedAgentModel` when each actual model request needs its own cost reservation and usage record. The Host supplies an immutable `ModelAttemptPolicy`, an estimate for the exact request, and a `ModelAttemptStore`.

- `STRICT` requires a trustworthy upper bound in the Host's billing unit. A missing bound prevents dispatch. If reported cost exceeds that bound, execution fails with `MODEL_COST_BOUND_VIOLATED`, retaining the reported usage. This also stops retries of otherwise retryable known failures.
- `ESTIMATED` allows the reported cost to exceed the estimate and records the overage.

```java
var policy = new ModelAttemptPolicy("provider-contract-v1", ModelAttemptPolicy.CostMode.STRICT,
        true, Duration.ofSeconds(30), 2, Set.of());
var accounted = new AccountedAgentModel(rawModel, attemptStore, policy,
        exactRequest -> providerContract.upperBound(exactRequest), Clock.systemUTC());
var agent = Agent.builder().id("assistant").version("1").instructions("Answer")
        .model(accounted).build();
```

Set `generationOnly` to true only when the Host can establish that the remote operation generates data without executing hosted tools, writing business data, or changing shared remote conversation state. The model may suggest tool calls; Longo executes only the accepted response. Do not enable this recovery policy for hosted agents or operations with unknown side effects.

## What happens on each request

Before invoking the underlying model, Longo reserves cost, assigns a distinct physical attempt identity, and binds it to the exact request. After emitting the reservation event, it checks cancellation and the call deadline again. If the dispatch owner stops before entering the provider, `cancelBeforeDispatch` records zero usage and closes an open reservation as a non-retryable failure. A decision already committed by another observer remains unchanged. For generation-only calls, the dispatch owner also asks the store whether the original response window has closed, using the authoritative store clock. If recovery has already closed the window, do not enter the provider. The owner that has not dispatched can record zero usage for a closed NO_USABLE_RESPONSE attempt. After the store check, test cancellation and deadlines again; an open window is not a dispatch lease. Cancelling the returned completion stage only stops waiting; use the cancellation token to request cancellation of the call.

A timeout closes the response acceptance window. `NO_USABLE_RESPONSE` does not establish that the provider did no work or incurred no charge. An unresolved reservation still counts against the budget when evaluating a new attempt.

Known failures can be retried only when their error code is explicitly allowed by the policy. The Product retry decorator honors `singlePhysicalAttempt`. The native OpenAI adapter disables SDK retries on its own service view without changing the borrowed client. That alone cannot establish single dispatch for the entire transport chain. Borrowed OpenAI SDK clients and Spring AI ChatModel instances reject reserved single-physical-attempt requests by default. Set the builder's `singlePhysicalAttemptGuaranteed()` only after verifying that SDK retries, transport replay, redirects and nested model requests are disabled. First-party OpenAI, Zhipu and Anthropic packs use controlled transports tested with real HTTP fixtures. This declaration does not prove that a failed or cancelled remote request did not execute.

## Accept responses and record charges

The response and window closure compete at one atomic write point in the attempt store. A late response cannot replace an accepted response or trigger tools. Late usage may still be recorded for the original attempt.

When the model reports a terminal response or failure, the accounting wrapper closes admission of new preview events and commits the original response, failure or usage without holding the preview delivery monitor. An already running preview callback may delay completion of the returned stage, but cannot postpone that original evidence write or turn a timely committed response into a late one. Keep custom preview callbacks bounded and nonblocking; read the retained attempt to recover the original result.

`respond` uses the provider response ID as the charge identity, or `response` when no ID is available. Subsequent reports of the same billing item must reuse that identity. Identical evidence is idempotent. If reports conflict, the billing view uses the largest reported amount and marks the conflict instead of summing the reports. This is a conservative unsettled view, not a final invoice.

`usage(runId)` derives the billing view without releasing unknown reservations back into the active decision budget or rewriting the completed result. Accepted assistant messages retain unknown-usage flags and `runtime.accounting.*` attempt references; the original provider response remains immutable in the store. Accounting is per Run, not a tenant-wide quota service.

## Store accounting records

For Local execution, use a Host-owned `InMemoryModelAttemptStore` with bounded retention. Choose a persistent implementation if billing records must survive a restart.

For Durable execution, install migrations from `db/longo/durable` (`V1__evidence.sql` already contains the initial accounting schema), use `PostgresModelAttemptStore`, and bind the model with `DurableModelBinding.accountedGeneration`. Worker-loss recovery uses the ordinary bounded CompileFlow retry policy. It checks the original attempt first and does not dispatch an already reserved identity again. CompileFlow schedules and leases the logical provider Effect; Longo records physical requests and costs.

PostgreSQL fixes the tenant scope at store construction, serializes short transactions by tenant and Run, and checks the response deadline against the database clock. No external I/O occurs under the accounting lock. Usage records are append-only, response decisions are write-once, and unknown reservations cannot be cleared. Retain records for as long as the Run's accounting obligations require, not merely until execution ends.

## Recover after a worker crash

If a worker dies after accepting a response but before recording the Longo observation receipt, recovery imports the original response and its original acceptance time through the normal reducer and receipt path, even if the Run deadline has passed.

For an open generation-only attempt, wait for the original acceptance window to close before considering another attempt. Never resend the original dispatched identity. For a known failure, recovery uses the persisted error code, retry decision and earliest retry time, including any provider delay hint. It does not recompute that decision after worker replacement, even if the crash occurred between committing the failure and reserving the next attempt. Non-retryable failures and strict-bound violations also retain their original time and classification. If the bounded message or response metadata cannot hold the accounting evidence, reject with `MODEL_ACCOUNTING_EVIDENCE_LIMIT` and retain the raw provider evidence.

## Integrate with Product and decorated models

The Product Host accepts an accounted model through its model supplier or a `ProductProviderFactory` returning an accounted `ProductModelHandle`. The wrapped model records each physical attempt and respects single dispatch. The accounting layer decides whether to reserve again and retry so every physical request has its own reservation. Product Durable selects bounded recovery only for explicitly accounted generation-only models; ordinary models retain manual recovery. The store must remain stable across task and deployment reconstruction, and the pinned application artifact must cover the policy and cost contract. No built-in provider receives an assumed trustworthy price bound.

`ResolvedModel` explicitly binds a decorated model's generation entry and authorized `ModelAttemptEvidence` reader to the same model identity and immutable policy. Generation uses the declared entry; recovery uses the declared reader. Neither unwraps tracing, authorization or routing decorators. Compatibility constructors recognize direct accounted adapters during assembly. With `ProductModelHandle.owned`, return `Invocation(model, attemptEvidence)` from the assembly callback and apply Host instrumentation to the physical provider before wrapping it with accounting and logical decorators. The handle alone owns provider closure; the reader has no separate lifecycle.

## Request identity and deployment compatibility

Accounting and Harness use `ModelRequestProjection` for messages, tool calls, resources, continuations, tool-result admission facts, tool contracts, options and the final schema. List order, sorted map keys, collection lengths and optional-field presence all participate. Raw tool input and schema strings preserve exact UTF-16 code units; numbers retain exact decimal values without conversion to double.

Accounting binds the model and policy separately from Harness evidence. Accounting uses `cfa-model-binding-v3` when an execution scope is present and `cfa-model-binding-v2` otherwise. Harness request evidence uses `compileflow-provider-request-evidence/v3`. The shared request projection uses `compileflow-model-request/v2` when any continuation carries a route fingerprint and retains `compileflow-model-request/v1` otherwise. Ordinary Unicode text retains its UTF-8 digest; strings with isolated surrogates use a distinct marker and exact code units. Agent definition numbers use `decimal-v2`: a normalized signed coefficient and long scale, without scale overflow or exponent expansion. The corrected encoding changes definition digests containing numeric values. Preserve older evidence with its original deployment artifacts; do not treat it as a match for the new domains. Deployment compatibility remains the Host's responsibility. Neither CompileFlow nor Longo automatically migrates historical bindings.

## Execution scope

A logical model ID names a model binding in a definition. It is not proof that
two clients use the same endpoint or transport configuration. An adapter may
provide an immutable, non-secret SHA-256 `AgentModel.executionScope()`.
Accounting, detached evidence readers, prepared Harness steps and Durable
binding identity retain this scope. A changed scope cannot adopt an original
physical-attempt outcome, even if the Run, Turn, logical model ID and request
are identical. Decorators must forward it without substitution.

Unscoped application models keep their existing request identity; their Host
must distinguish incompatible bindings through the model ID and deployment
contract. First-party native and bridge adapters provide scopes. Borrowed
OpenAI/Spring AI models without a qualified route are instance-scoped:
reconstructing one does not prove ownership of an old attempt. Use explicit
non-secret route identity for qualified reconstruction. Never derive route or
execution scope from API keys. Endpoint identity is not proof of account or
tenant identity. The Managed release/binding contract separately retains
declared endpoint, account and credential-slot identity. Old unscoped attempt
evidence is not silently rebound to a newly scoped adapter.

Spring AI can resume a private tool round on the same declared route. To
recover an accounted result after reconstructing a borrowed `ChatModel`, also
supply `SpringAiModel.Builder.executionSettings` with a stable, non-secret
identity for the settings your host owns. Include any provider-specific
defaults, transport settings, custom options factory and failure classifier.
Without both declarations, accounting is scoped to the current adapter
instance. The bridge binds invocation mode, the single-attempt declaration and model capabilities. With a qualified route and settings identity, the default options factory snapshots its portable defaults and includes model, temperature, maxTokens, topP, topK, frequencyPenalty, presencePenalty and stopSequences in the scope. This is not automatic inspection of the SDK or custom factories: keep the declared settings immutable for the binding, and change the identity whenever their behavior changes. The Anthropic and Zhipu product packs supply their SDK timeout. Keep the original adapter
version alongside evidence written under an earlier Spring AI scope format.
