# Durable model progress previews

English | [简体中文](TRANSIENT_MODEL_PROGRESS.zh.md)

Use model progress to show text and tool-call previews while a Durable Run is active. Stream fragments are temporary display data, not committed execution results. The final response, original observation receipt, source selection and CompileFlow continuation still use the durable execution path. Individual tokens are not written to the session event log or Outbox.

## Application wiring and lifecycle

The built-in `manual`, `agentDefault` and `accountedGeneration` bindings and first-party Managed accounted executor forward existing `ModelStreamEvent` values. Create a shared bounded delivery and attach it with `withProgress`:

```java
try (var progress = new DurableModelProgressDelivery(batch -> displayPreview(batch))) {
    var binding = DurableModelBinding.agentDefault(agent, exactModelSha256)
            .withProgress(progress);
    // Register binding in the original DurableAgentDeployment / resolver.
    // For ManagedAccountedModels.bind(...), attach progress to the returned binding.
    try (var host = openExistingHost(binding)) {
        host.start();
        serveRequests(host);  // Read final results from the existing Session/Run API.
    }
} // Close the Host before progress; share the delivery.
```

The three application functions in the example, `openExistingHost`, `displayPreview` and `serveRequests`, represent your existing host assembly, UI and service entry points. Multiple bindings can share one delivery. Close the Host first, then the delivery you created. The Host does not close borrowed delivery. A missing or disconnected observer does not stop execution or recovery.

`withProgress` changes only observation. It does not replace the model, executor or reconciler, change the semantic deployment digest, or bypass the trusted Managed accounting bindings. Java record equality includes the delivery object; use `DurableAgentBindingIdentity` rather than binding equality when checking recovery identity.

A custom three-argument `DurableModelExecutor` supplies a final response only. To provide progress, implement the four-argument overload and pass the supplied sink to the provider. It must still return the final response. For an existing `AgentModel`, use `DurableModelExecutor.fromModel(model)`.

## Observation boundary

Each batch carries the original `runId`, logical model `turnId` and `effectId`. Its process-local `streamId` identifies this display stream only, not a recovery point or business idempotency key. Adjacent text can be merged, but never across model or tool events. Accounted model `model.attempt-reserved` events retain their original attributes.

`throughSequence` counts observed source events in this stream. It is not a cursor for reading durable history or restarting execution. `observationClosed=true` means observation ended: the model might have returned, failed, timed out, become unknown, or exhausted the buffer. Read the actual Run result to learn its outcome.

`invokeProvider` closes the observation at every exit from its wait. A timeout stops the preview without canceling the original model future or discarding its accounting and late observations. Late callbacks cannot reopen the stream. Reading a stored response or recovering a receipt does not produce a new token stream.

## Backpressure, failure and close

One delivery lazily starts at most one daemon worker.

| Limit | Value |
|---|---|
| Retained streams | 64 |
| Pending events per stream | 64 |
| Pending UTF-16 payload characters per stream | 65,536 |
| Maximum merged text fragment | 8,192 characters |
| Batch currently inside the consumer | At most one, with the same event and payload bounds |

If a buffer fills, the delivery closes that stream and reports `truncated=true`. It preserves the observed prefix within the bounds, not text after a gap. Full stream capacity rejects only the new observation, counted by `rejectedStreams()`. Observer runtime exceptions are isolated and counted by `observerFailures()`. Model execution, controls and result storage do not wait for the consumer.

`close()` discards queued previews, rejects new observations and interrupts the worker without waiting for arbitrary callback code. A selected callback may still finish; a callback ignoring interruption can still occupy that one daemon thread. Return promptly from the consumer and use a separate bounded UI or network channel for slow I/O.

## Display and restart

Label preview text as temporary. When the committed result arrives through the original API, replace the preview and ignore late batches. Never execute partial tool arguments or infer success from `observationClosed`.

After reconnection or restart, read committed results and durable events through the original authority. The transient tool-call and provider progress shown here can contain sensitive information; do not treat the general progress delivery as the redacted public Managed model-text preview. The preview stream has no replay guarantee. If the application saves its own display snapshot, mark it non-authoritative; do not use it for recovery, billing or source adoption.

## Standalone artifact consumption and targeted verification

The [standalone model progress example](../../../examples/durable-model-progress-standalone/README.md) depends on the public Maven artifact, without Testkit or internal classes. It demonstrates wiring the model adapter and closing its resources. It does not run the database/CompileFlow worker path.

`DurableModelProgressRuntimeTest` exercises the real `invokeProvider` path, including a slow consumer, timeout, late events and unchanged deployment identity. `DurableModelProgressDeliveryTest` checks both buffer limits, adjacent text merging, attempt boundaries, worker and stream limits, exceptions and close. `ManagedAccountedModelsTest` checks that progress preserves the original accounting execution and evidence bindings.
