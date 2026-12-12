# Provider meter request admission

English | [简体中文](README.zh.md)

This optional evaluation proxy counts requests admitted to the upstream service before dispatch. Use it to limit the number of evaluation requests and record usage. The counters do not establish a monetary fee cap or qualify a five-pair comparison.

## Configuration and ownership

Use `--provider-meter --model deepseek-flash` with both
`--provider-max-requests-per-arm` and `--provider-max-requests-total` explicitly
supplied. There is no default request quota or monetary amount. The same per-arm
quota applies independently to every declared task/arm, and one shared owner
enforces the total across the evaluation. The existing task set and execution
order are preserved. The strict request-budget profile currently accepts only
canonical `deepseek-flash`; other model profiles can use the existing diagnostic
meter and remain unverified.

A request reserves from both counters under one lock before upstream dispatch.
The fixed model, exact Chat Completions path, upstream and text/function-tool
profile are checked before admission. No reservation is refunded, even when
usage is observed. Transport errors, incomplete observation and arm shutdown
retain UNKNOWN counts. A closed arm cannot reopen under that owner. Late
completion cannot erase a retained UNKNOWN. The final `provider-budget.json`
records the whole owner, including aborted evaluations. Restart/resume is not
supported, and a new process/output is not a continuation of the old budget.

The meter does not follow redirects. In budget mode it also converts upstream
3xx responses to a fixed 502 without forwarding Location or Refresh, preventing
the downstream baseline fetch from following outside the meter. Diagnostic-only
meter behavior is unchanged.

## Evaluation-only Product composition

[ProviderMeterProductHost.java](ProviderMeterProductHost.java) extends the existing
Product Host through its protected model/capability supplier seam. It is compiled
during first-party adapter bundling and selected using the existing AppServer
Host property; it is not installed as a production ServiceLoader implementation.

The logical configuration preserves the original explicit endpoint, or its
absence when the native default was selected. Only the native transport URI uses
the evaluator-owned loopback address. Capability, pricing and usage dialect come
from the original Product factory. Arbitrary loopback and custom endpoints keep
their original unknown capability/pricing behavior.

Main calls and the original title supplier use this transport. The title model is
still selected by ProductModelCatalog (official DeepSeek titles use Flash/off/64).
The existing Product compaction path uses the main model; its logical call limits
and policy are unchanged. Physical retry, title and compaction dispatches that
reach the meter all consume the same task/arm quota. These are source wiring
facts, not evidence that an offline fixture automatically triggered every one of
those Product behaviors.

Bundling fresh-compiles the thin Host against the built Product runtime and
records every classpath entry, the Java argument file, the Host JAR and Java
executable. The controller rechecks those inputs before each arm. The original
Product client used to obtain the public dialect/profile is never invoked; it
and the routed native client are both owned and closed by the returned handle.

Classpath admission rejects empty components, duplicate canonical entries, the
platform delimiter inside a resolved entry and a final component equal to `*`.
The generated Host JAR path is checked before build setup; an explicitly supplied
classpath is also checked before directory creation. The default dependency
classpath can be checked only after Maven produces it, and is rejected before
compilation if invalid. Argument-file quoting does not escape Java classpath
separators. Final input hashes and per-arm identity checks remain required.

The meter remains a diagnostic transport (urllib HTTP/1.1 without connection
reuse). Retaining capabilities does not make absolute latency measurements
equivalent to unmetered native HTTP/2.

## Fee evidence and comparison

Meter schema version 4 separates observed usage from confirmed final usage.
Partial response values remain in the diagnostic token totals and every admitted
request remains in the denominator. `responsesWithFinalUsage` counts only a
successful HTTP response whose SSE terminal or complete JSON body was observed
and whose response was closed successfully. `usageComplete` requires a nonempty
request set with final usage for every request. Cache, reasoning and calculated
cost completeness, and paired token/cache/cost admission, require that same
evidence. Version 3 and missing finality fields are rejected by the current
comparison loader; retained historical files are not upgraded.

`calculatedFromUsage` and `priceSource` identify complete usage multiplied by
supplied prices; `providerDebitVerified` and `feeBoundTrusted` remain false.
Incomplete usage leaves `cost.reported=false` and `cost.value=null`. This is
not provider debit evidence and never returns trusted monetary headroom.

Every current meter record must match the explicit frozen plan's currency, price
source, schedule and all three finite nonnegative decimal rates. Direct
aggregation also rejects mixed rate identities, including equal labels with
different actual unit prices. An explicitly unpriced plan admits only unpriced
records. Missing plans or inconsistent identities are rejected before amount
differences or cost evidence are published; historical files are not rewritten.

The original quality gate continues to return `UNVERIFIED` and
`quality.passed=false`. No caller flag, supplied price or approximate token
estimate promotes it. A request-count ceiling does not prove a token or fee upper
bound, and the fixed five tasks/ten arms are not reduced to obtain a pass.

Primary references:

- https://api-docs.deepseek.com/api/list-models/ defines integer metadata fields,
  but its example is not an authenticated account observation.
- https://api-docs.deepseek.com/api/create-chat-completion/ explicitly specifies
  the Chat max_tokens integer range 1..393216 and constrains input plus generated
  tokens by the context window. That documented parameter ceiling alone does not
  prove current-account metadata, actual debit or a trusted monetary bound.
  The different Responses API wording is not silently imported into this Chat profile.
- https://api-docs.deepseek.com/quick_start/pricing/ supplies token prices and
  separately charged server tools. This strict request profile accepts client
  function tools only.

## Offline verification

From this repository, with Python 3.10 or later:

```sh
cd evals/code
python3 -m unittest provider_meter_finality_test provider_meter_rate_test \
  provider_meter_host_classpath_test \
  provider_meter_request_budget_test \
  provider_meter_test provider_meter_header_ownership_test \
  deepseek_pair_physical_budget_test deepseek_pair_test
```

The tests use reproducible synthetic inputs, in-memory responses or local fake
HTTP servers. The public gate does not depend on archived private trial reports
and makes no Provider calls. Contract tests validate admission and accounting;
they do not certify a historical score or current model quality.

The Java [ProviderMeterHostOracle](ProviderMeterHostOracle.java) can be fresh-compiled alongside the thin Host
against an actual ProductHost runtime classpath. With no arguments it performs
profile/compaction construction checks and sends no request. Its optional
argument is exclusively for an owned loopback fixture; it performs three explicit
native calls and does not claim automatic title/summary execution. Qualification
also uses the real AppServer main with this Host for initialize/shutdown in an
isolated working directory. No model account, PostgreSQL service, OCI container or
VM is required by these offline checks.
