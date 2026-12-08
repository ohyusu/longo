# Model attempt accounting

The default model contract remains **reported usage**: `RunLimits.maxCost` compares usage reported by the adapter. It is not a pre-dispatch monetary guarantee. No Provider price or upper bound is inferred from characters or token estimates.

`AccountedAgentModel` is an explicit Local/Durable profile. The Host supplies an immutable `ModelAttemptPolicy`, a cost estimate for the exact request, and a `ModelAttemptStore`. `STRICT` requires an attested upper bound in the Host-normalized billing unit. `ESTIMATED` permits actual overage and reports it. A Provider exceeding an attested strict bound produces `MODEL_COST_BOUND_VIOLATED`; the actual usage is still retained. A missing bound rejects before dispatch.

```java
var policy = new ModelAttemptPolicy("provider-contract-v1", ModelAttemptPolicy.CostMode.STRICT,
        true, Duration.ofSeconds(30), 2, Set.of());
var accounted = new AccountedAgentModel(rawModel, attemptStore, policy,
        exactRequest -> providerContract.upperBound(exactRequest), Clock.systemUTC());
var agent = Agent.builder().id("assistant").version("1").instructions("Answer")
        .model(accounted).build();
```

The boolean `generationOnly` is a trusted Host attestation, not a model-supplied flag. It means the remote operation only generates data: no hosted tools, business writes, or shared remote conversation mutation. Tool-call suggestions are allowed; the Runtime executes only the committed response. Do not use this exception for hosted agents or unknown side effects.

Each physical attempt reserves cost before calling the delegate, receives a distinct Provider-visible occurrence, and keeps the exact request binding. A timeout closes only the response acceptance window. `NO_USABLE_RESPONSE` does not mean the Provider did not execute or charge. The old reservation remains charged to the decision budget before a new attempt can reserve. Known failure retries require an explicit failure-code allowlist. The existing Product retry decorator honors `singlePhysicalAttempt` and cannot hide another call inside an accounted attempt. For borrowed OpenAI SDK clients and Spring AI ChatModel instances, the adapter rejects a reserved physical attempt unless the Host declares a verified configuration with `singlePhysicalAttemptGuaranteed()`. The Host must establish that SDK retries, transport replays, redirects and nested model calls are disabled. This is a trust contract, not automatic proof of arbitrary third-party code. First-party OpenAI, Zhipu and Anthropic packs configure their owned clients for single dispatch and exercise real protocol fixtures; the claim is not a guarantee that a failed or cancelled remote request did not execute.

The runtime checks the cancellation token and the call deadline again after the reservation event, before entering the Provider. If the dispatch owner stops at that point, `cancelBeforeDispatch` records zero usage. An open reservation becomes a terminal failure with no retry. If a concurrent observer already closed the response window, the store preserves that decision. A caller can stop waiting for its completion stage independently. Use the cancellation token to request cancellation of the call.

A response and window closure compete at one atomic write point in the attempt store. Late text cannot execute Tools or replace the chosen response. Late usage is appended under its original attempt and charge identity. Identical evidence is idempotent; conflicting charges are visible and never added twice. `respond` uses the Provider response ID as its charge identity, or `response` when the Provider has no ID. Later evidence for that same billing item must reuse this identity; a random new ID would falsely describe another charge. Only distinct real billing items may use distinct IDs. If reports for one item conflict, the view uses the maximum reported amount and marks the conflict; this is a conservative unsettled view, not an exact bill. `usage(runId)` is a derived billing view. It never returns an unknown reservation to the active decision budget or rewrites an immutable completion. Completion retains unknown usage flags and `runtime.accounting.*` attempt references in its accepted assistant message; the original Provider response remains immutable in the attempt store. This is per-Run accounting, not a cross-Run or tenant quota service.

For Local execution use a Host-owned `InMemoryModelAttemptStore` with bounded retention. For a saved Local product that requires crash-surviving billing evidence, use a persistent store; an in-memory profile makes no restart guarantee. For Durable execution install the `db/longo/durable` migration location; its `V1__evidence.sql` initial schema already includes model-attempt accounting. Use `PostgresModelAttemptStore` and bind with `DurableModelBinding.accountedGeneration`. Use the ordinary CF bounded retry policy for worker-loss recovery; there is no extra Agent recovery worker. A retry first inspects the original attempt and cannot re-dispatch an already reserved identity. CF remains the scheduler and lease authority for the logical Provider Effect; individual physical attempts and cost facts belong to Longo.

The PostgreSQL implementation serializes short accounting transactions by tenant and Run, performs no external I/O under that lock, and checks the response deadline with the database clock. Tenant scope is fixed when constructing the store. Usage evidence is append-only, response decisions are write-once, and unknown reservations cannot be cleared. These facts must be retained with the Run's accounting obligations; automatic accounting retention is deliberately not inferred from execution completion.

The Product Host accepts this profile through its existing model supplier or a `ProductProviderFactory` returning an accounted `ProductModelHandle`. Host telemetry and retry instrumentation remain inside accounting, so every real call is reserved. Product Durable selects the bounded recovery binding only for an explicitly accounted generation-only model; ordinary models keep their existing manual recovery contract. The supplied accounting store must be stable across task/deployment reconstruction, and the policy/cost contract must be covered by the application's pinned artifact identity. This is an application configuration point; no built-in Provider is silently assigned a trustworthy monetary bound.

The ledger persists the original response acceptance time. If a worker dies after that commit but before the Longo observation receipt, recovery imports the accepted response with its original timestamp, even after the Run deadline, and uses the ordinary reducer/receipt path. An OPEN generation-only attempt waits for its original window before considering another attempt; it never repeats the dispatched identity. Known failures persist the original error code and a retry decision/not-before time derived from the reserved policy and Provider delay hint. Worker replacement uses that frozen decision, including the gap after failure commit but before reserving the next attempt. Non-retryable failures and strict-bound rejections also retain their original observed time and classification across the pre-receipt crash gap. Accounting metadata uses the existing bounded message/response envelopes; exhaustion is an explicit `MODEL_ACCOUNTING_EVIDENCE_LIMIT` rejection with the raw Provider evidence retained.

Accounting and Harness evidence share an explicit `ModelRequestProjection`: every message, ToolCall, resource, continuation, Tool-result admission fact, tool contract, option and final schema participates. Lists retain order; maps sort keys; collection lengths and optional presence are framed. Tool raw input and schema strings remain exact UTF-16 code units, while option numbers retain exact decimal value semantics without conversion to double. Accounting binds model/policy separately from the Harness evidence domain. The corrected domains are `cfa-model-binding-v2` and `compileflow-provider-request-evidence/v3`; existing records from older domains must stay with their original deployment. They are never silently treated as matching corrected evidence. Deployment compatibility remains a Host responsibility.

A decorated model binds its generation entry and its authorized `ModelAttemptEvidence` reader explicitly through `ResolvedModel`; both retain the same model identity and the captured immutable accounting policy. Generation always calls the declared entry, and accepted-outcome import calls the declared reader. Neither path unwraps a tracing, authorization or routing decorator. The compatibility constructors still recognize a direct accounted adapter at assembly time. For Product composition, `ProductModelHandle.owned` accepts an assembly callback returning `Invocation(model, attemptEvidence)`: apply the supplied Host instrumentation to the physical Provider before adding accounting and logical decorators. The handle remains the sole owner of Provider closure; an evidence role does not acquire a second lifecycle.

Identity encoding also preserves Java strings containing isolated UTF-16 surrogates. Normal Unicode text retains its existing UTF-8 digest; the isolated-surrogate path uses a disjoint marker followed by exact code units. Agent definition numbers use `decimal-v2`, a normalized signed coefficient and a long scale, preserving exact numeric equality without scale overflow or exponent expansion. This necessary correction changes definition digests containing numeric values. Applications retain the original deployment artifacts for historical bindings; CF and Longo do not add automatic version compatibility or migration routing.


### Execution scope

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
