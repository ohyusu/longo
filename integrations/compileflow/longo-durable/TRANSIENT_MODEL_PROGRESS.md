# Durable transient model progress

English | [简体中文](TRANSIENT_MODEL_PROGRESS.zh.md)

Model stream fragments are for display and telemetry during the current execution only. Final Provider response, original observation receipt, source selection and CF continuation remain stored and recovered through the original path. This feature does not write every token, insert transient fragments into AgentEvent, Session event cursor or CF outbox, or introduce a recovery state machine.

## Application wiring and lifecycle

Default `manual`, `agentDefault`, `accountedGeneration` and first-party Managed accounted executor all forward existing `ModelStreamEvent`. Application creates one shared bounded delivery and calls `withProgress` once on model binding:

```java
try (var progress = new DurableModelProgressDelivery(batch -> displayPreview(batch))) {
    var binding = DurableModelBinding.agentDefault(agent, exactModelSha256)
            .withProgress(progress);
    // 将 binding 放入原 DurableAgentDeployment / deployment resolver。
    // 如使用 ManagedAccountedModels.bind(...)，同样对返回值调用 withProgress(progress)。
    try (var host = openExistingHost(binding)) {
        host.start();
        serveRequests(host);  // 仍从原 Session/Run API 读取最终结果
    }
} // 先关闭 Host，再关闭 progress；不得为每个 token 或每个 Run 新建线程池
```

Here `openExistingHost`, `displayPreview` and `serveRequests` are existing application assembly, display and service entry points. Delivery may be shared by multiple bindings and is closed by the application that created it. Host does not close borrowed delivery. Execution and recovery continue when no consumer exists or consumer disconnects.

`withProgress` does not wrap or replace model, executor or reconciler, nor change semantic deployment digest. It retains original trusted closure of Managed accounted model/evidence/executor. Java record structural equality includes delivery configuration; execution and recovery must use existing `DurableAgentBindingIdentity`, not binding object's `equals` as deployment digest.

Custom three-argument `DurableModelExecutor` represents an adapter that provides final response only; optional four-argument overload represents incremental observation capability. Custom adapters needing streaming should override four-argument overload and pass sink unchanged to Provider. Stream events cannot replace final response. General AgentModel adapters can use `DurableModelExecutor.fromModel(model)`.

## Observation boundary

Each batch retains original `runId`, logical Provider `turnId` and `effectId`; process-local `streamId` distinguishes only one display lifetime, not business idempotency key or recovery identity. Accounted model `model.attempt-reserved` events and attributes remain unchanged. Adjacent text may merge but never across Provider/tool events.

`throughSequence` counts only original events seen by this projection. It cannot query history or resume execution from a checkpoint. `observationClosed=true` means only that projection closed, possibly due to normal return, failure, UNKNOWN, timeout or buffer exhaustion; never that result succeeded or committed.

`invokeProvider` closes projection at every exit of physical await. Closing progress on timeout does not cancel original Provider future or discard original invocation accounting or late facts. Later callbacks cannot reopen projection. Reading committed responses, reconciling or recovering old receipts does not fabricate a new token stream.

## Backpressure, failure and close

Each delivery has at most one lazily started daemon worker and retains at most 64 streams. Each stream's pending delivery buffer is bounded by both 64 events and 65,536 UTF-16 payload characters; at most one equally bounded batch is being processed by consumer. Adjacent text merges only up to existing ModelStreamEvent fragment limit of 8,192 characters.

Buffer exhaustion closes that projection and delivers `truncated=true`, retaining bounded observed prefix without splicing text after lost boundary. Full delivery stream slots reject new observation and count through `rejectedStreams()`, without rejecting model invocation. Observer RuntimeException is isolated and counted by `observerFailures()`. Provider, control and final-result storage do not wait for observer. A slow consumer never causes a new thread per stream.

`close()` discards pending progress, stops new observation and interrupts the sole worker without waiting for arbitrary application callbacks. A selected callback may finish; consumers ignoring interruption may still occupy that one daemon worker. Application consumer should return promptly and keep network/UI I/O in its own bounded display channel.

## Display and restart

Client should explicitly label content as transient preview. After receiving committed result from original API, replace preview with it and ignore later transient batches. Do not execute partial tool arguments as commands or infer Run business terminal state from `observationClosed`.

Reconnection or process restart reads only existing committed results and durable events; local token fragments have no replay promise. If application stores separate display snapshot, label it nonauthoritative for execution and do not feed it to recovery, billing or source adoption.

## Standalone artifact consumption and targeted verification

The [standalone public artifact example](../../../examples/durable-model-progress-standalone/README.md) depends only on public Maven artifact, not testkit or internal classes. It demonstrates actual sink wiring at model adapter boundary and resource closure, not end-to-end operation through database/CF workers.

`DurableModelProgressRuntimeTest` covers actual `invokeProvider` path, verifying slow consumer does not block response, timeout does not cancel original future, closure cannot reopen and semantic deployment digest is unchanged. `DurableModelProgressDeliveryTest` covers dual bounds, adjacent merge, attempt boundary, worker/stream limits, exception isolation and close cleanup. `ManagedAccountedModelsTest` verifies progress preserves original trusted execution/evidence closure.
