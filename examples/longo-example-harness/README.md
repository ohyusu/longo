# Embedded Harness quickstart

English | [简体中文](README.zh.md)

JDK 17; depends only on Harness. No CLI, HTTP Service, CF, database or cloud credentials are required.
This example ships with source: it participates in reactor compilation and tests, publishes no Maven artifact, is not in the BOM or stable API, and offers no standalone application distribution.
The install below is for local source execution only and does not establish Central publication qualification.

```sh
./mvnw -B -ntp -pl :longo-example-harness -am install
./mvnw -q -pl :longo-example-harness exec:java
```

Output:

```text
Order A-1 is paid.
Order A-1 is paid.
scope=PROCESS_LOCAL; verification=NOT_REQUESTED; turns=2
```

## Complete two turns in order

The full implementation is [EmbeddedOrderAgent.java](src/main/java/io/github/ohyusu/longo/example/harness/EmbeddedOrderAgent.java):

1. Obtain `SessionAccess` under one `HarnessAgent` owner, retain original CREATE scope/key and create a Session.
2. Retain the first SUBMIT key and read `TurnRef` from the admission receipt. Use `SessionReads.awaitTerminal(...)` to await that exact Turn, then `SessionReads.messages(...)` to read messages from the same fixed cut.
3. Submit the second input on that Session with a new command key and repeat observation. Only new logical input uses a new key; look up an unconfirmed original command by its original scope/key.
4. Close the `SessionHandle` when finished observing, and close `HarnessAgent` when the entire Local owner lifecycle ends. The application separately closes the models and other borrowed resources it created.

One Session admits two inputs; each Turn executes a real local read-only Tool. `RecordedModel` is a deterministic offline model. This example demonstrates SDK and Tool loop wiring, not measured cloud model quality or cost. Production models are explicitly injected through `AgentModel`.
`HarnessPresets.businessReadOnly()` checks effect declarations at Tool dispatch; no non-READ_ONLY Tool can execute.

The example uses the shared typed contract returned by `HarnessAgent.sessionAccess()`. Remote consumers use `AgentClient`, which implements the same `SessionAccess`. Retain original CREATE/SUBMIT scope/key before sending; admission receipts and Turn outcomes are separate. For unconfirmed admission, look up `creationCommand`/`command` first, rather than resending with a different key. Read output through fixed-cut `outputs` and `content`.

`SessionHandle.close()` only detaches the current observation handle. It does not close the Session, cancel a Turn or close borrowed models/tools.
`cancelTurn` is explicit business control; when queued cancellation wins first, both model and Tool entry counts are zero. `closeNewWork` rejects new submissions and `sealCommands` rejects new logical commands, while original-key lookup and replay remain available. Final resource closure belongs to the `HarnessAgent` owner.
Observation caches are bounded, with explicit errors for expiry or exhausted capacity. Lookup errors do not mean an original command was not admitted.

## Bounded observation and output reads

`SessionReads` is appropriate for application or command-line threads:

```java
TurnResponse observed = SessionReads.awaitTerminal(
        session, originalTurnRef, Duration.ofSeconds(10));
var messages = SessionReads.messages(session, observed, Duration.ofSeconds(10));
```

Each invocation uses one cumulative monotonic deadline; it does not grant a fresh full timeout to each page or lookup.
Output reads default to at most 64 pages, 1,000 outputs and 4 MiB of declared message material; adjust explicitly with `SessionReads.MessageReadLimits`.
It first validates the fixed cut, complete count, duplicate IDs, cursor cycles and cumulative bytes, then reads message material while preserving original `OutputRef` and all message parts. It neither truncates silently nor treats the last sentence as business success.
The material byte bound is not a bound on decoded heap memory. The original reader continues to authenticate material and current disclosure permissions.

TERMINAL means only that execution ended; verification, effects, delivery and publication must be evaluated independently.
WAITING or BLOCKED does not trigger automatic approval, resubmission or unblocking; when interaction is required, the caller explicitly observes and responds to the original Interaction.
Timeouts, thread interruption and lookup failure neither cancel the original Turn, mutate its asynchronous result nor close a borrowed handle.
The caller may retain original scope/key/receipt and continue observation later.
This is a blocking convenience helper for application threads; `SessionHandle` implementations must return asynchronous stages promptly and configure deadlines for synchronous I/O occurring before stage return.

## Budgets, resources and next steps

One Local owner admits at most 64 Sessions cumulatively; this shared Session API defaults to 128 admitted Turns per Session, and CREATE can request a lower limit.
Completion or cancellation of a Turn, Session closure and handle detachment do not replenish those cumulative budgets.
Per-Turn `RunLimits` are independent of Session capacity; subsequent configuration updates do not change an already admitted Turn.
See [Local lifecycle, budgets and ownership](../local-session-standalone/README.md#local-lifetime-budgets-and-ownership) for exact limits, closure semantics and differences from lower-level `openSession(int)`.

Local retains facts of the current process incarnation, not cross-process recovery, approval Interaction or dynamic Release.
After this example, use the [independent Research application](../managed-application-standalone/README.md) to implement your own fixed-document READ Tool. Its default Local POM has no CF, Service or database dependency.
For HTTP use the [Local v1 entry point](../../services/longo-http/README.md); for durable execution prepare the service using Research's explicit Managed path.
The general Managed READ authoring API does not offer strong-approval WRITE; dedicated Refund / Workspace runtimes currently handle strong approval.
A shared interface does not establish identical persistence guarantees, and controlled examples do not measure real task quality or first integration cost.

## First two turns at a glance

This is a JDK 17+ embedded example with no CF, Managed service, database or cloud credential requirement.
Run the commands above, then follow `EmbeddedOrderAgent`: create one Session, submit the first input, observe
that exact Turn until terminal and read its output, then submit the next input with a new command key.
Keep the original scope/key before sending; an unconfirmed reply requires lookup of that command.
The deterministic model exercises the actual local Tool loop and does not measure live model quality.
`SessionReads` provides cumulative-deadline observation and fixed-cut, aggregate-bounded message reads.
A timeout never cancels the original work or mutates its future. Terminal progress, verification, effects,
delivery and publication remain separate facts. The helper blocks its caller and owns no execution authority.

`HarnessAgent` retains one process-local authority and owns its Session runners. A borrowed `SessionHandle`
only detaches when closed. Models, tools and explicit host executors remain the application's responsibility.
The owner admits at most 64 Sessions over its lifetime; this shared Session entry defaults to 128 accepted
Turns per Session and permits lower CREATE limits. Completion, cancellation and closure do not replenish
those totals. Per-Turn execution limits are frozen separately.

Continue with the [independent Research application](../managed-application-standalone/README.md) for your own
READ business code and optional Managed recovery. Its default Local build has no CF or database dependency.
The Managed READ factory publishes static tools over original definition resources; strong approval WRITE
currently requires the dedicated Refund or Workspace runtime and its actual Host/target qualification.
