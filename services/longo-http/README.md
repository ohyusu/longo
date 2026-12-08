# Longo HTTP

English | [简体中文](README.zh.md)

## One Session protocol, borrowing the original authority

`SessionHttpServer` owns only the HTTP listener and bounded workers. It creates no Session index, command ledger or execution loop.
Local and Managed use the same version-one request framing, strict JSON and transport handling. Available capabilities, original-key admission, command receipts, effect knowledge and durability are always determined by the original Session authority and its actual profile.

`AgentClient` is an asynchronous typed `SessionAccess` consumer. `SessionClient` is the first-party synchronous structured consumer of the same V1 protocol, not a second wire protocol. Both send each command once; disconnecting or cancelling local observation does not undo business work.

## Local entry point and lifecycle

```java
try (HarnessAgent agent = HarnessAgent.of(definition, AgentHarness.builder().build());
     SessionHttpServer http = SessionHttpServer.localV1(
         agent, authenticator, "tenant", "application", 0, 4, 64)) {
    // AgentClient.open(ClientOptions.of(http.uri(), ...)) uses the original SessionAccess authority.
}
```

`localV1` binds only to loopback. Closing HTTP stops the listener and confirms handler exit; it neither closes the borrowed agent nor cancels or seals Sessions. The application ultimately closes `HarnessAgent`; the same original Session can continue through Direct access.
In-process Session capacity comes from the Harness owner's lifetime limit of 64, not a new quota and index per listener. Closing an individual Session does not return the owner slot occupied by retained receipts. Constructor parameters independently bound request workers and their waiting queue.

After its first HTTP assembly, a Local authority remains bound to the same tenant/application throughout its lifetime. Multiple listeners in that domain share original creation scope, idempotent receipts and owner capacity. Cross-domain assembly is rejected at construction; listener closure does not remove the binding.
Local is PROCESS_LOCAL and promises neither cross-process recovery, persistent storage, distributed capacity nor production qualification.

## Current identity, permission and admission knowledge

Trusted assembly supplies `SessionRequestAuthenticator`, which resolves the stable actor, original owner binding and current permissions from actual credentials on every request. Tenant/application must match the fixed Local configuration. The complete actor and binding identify the owner; credential rotation does not change identity. Permissions are checked again on entering the original authority; a request body grants neither identity nor permission.
`SessionRequestAuthenticator`, `ManagementRequestAuthenticator` and their Principal / Permission values remain public authentication assembly contracts. Original `CommandIntentInput.IntentActor` / `ActorKind` are exactly supported identity values; constructing them validates structure only, not caller authentication or business authorization.

All commands retain their original `CFA-Command-Scope`, `Idempotency-Key` and intent. After response loss, look up the receipt using the original scope/key.
`ABSENT_AT_READ` describes only the current observation point; it does not prove that a concurrent request will never be admitted. 202 means admission only. Observe cancellation's applied outcome independently; do not infer remote stop, external-effect rollback or business success. HTTP never rewrites UNKNOWN or PARTIAL into success or absence of effects.

Request framing, authentication and permission failures use the original V1 error declaration. Projection or serialization failures after admission remain UNDETERMINED.
Browser ambient credentials and CORS are unsupported. Origin, duplicate JSON fields, trailing JSON and oversized bodies are rejected.
Transport request bodies are capped at 1 MiB, observation responses at 4 MiB and material responses at 16 MiB; the original authority may impose smaller business bounds.
HTTP entry-point authentication does not replace `ToolAdmissionGate` or target business permissions during Tool execution.

## Control lane and transport resources

HTTP uses three independent worker pools and queues:

| Lane | Workers / queued requests | Operations |
|---|---|---|
| Ordinary | `workerThreads` / `queueCapacity` | Create, submit, configuration updates, snapshots, events, outputs, effects, materials and model progress |
| Control | 2 / 8 | Cancel Turn or Context work, pause/resume, interaction responses, child settlement, Memory source revocation, close new work, seal commands, management policy updates and Release execution revocation |
| Recovery observation | 2 / 8 | Creation and Session command lookup, pause state, Turn, Interaction, Context and Child work observations, management policy/command/Release execution eligibility reads |

Recovery observations can read original operations during ordinary request congestion. A blocked recovery read cannot occupy cancellation or approval workers. All lanes still use the original authenticated handler for request decoding, permission checks and command admission. Classification grants no authority; separate capacity is not a guaranteed response time or proof that a control has finished.

The JDK ingress uses 2–4 fixed workers and a queue of min(128, queueCapacity + 16) for header parsing and handoff. The selected lane reads the body, authenticates, calls the authority and writes the response. On exhaustion or closure, exchanges not yet delivered to a handler are closed directly; ingress does not write an error body or drain incomplete input. Without a receipt, retain the original scope/key for lookup rather than interpreting disconnect as nonadmission.

The JDK reads headers before invoking the application handler, so incomplete headers cannot be routed to business control capacity. Public deployments must bound connections, header size/reception time and body/response transport at ingress. This class does not change global JDK properties or provide standalone protection against slow-header floods. Closing HTTP retires ingress and all three lanes, discards queued exchanges, and confirms handler exit within one shared five-second window. If shutdown is unconfirmed, keep borrowed resources alive until cleanup completes.

## Observations and current capabilities

`GET /v1/session-scope` returns original parent scope and profile offers. Session snapshot, Turn, outputs, effects, events and command lookup use existing V1 routes. `SessionObservationCodec` is the typed canonical writer shared by Direct byte measurement and complete HTTP responses. COMPLETE means only that enumeration in that scope is complete, not that all business effects are known.

Materials resolve the original retained root through original Session scope and digest, then check current READ. Another Session under the same owner cannot read solely by knowing a CAS digest.
Pagination tokens are verified by the original authority; HTTP neither decodes them nor substitutes a new observation point for expired or invalid fixed pages. Client item and byte limits fail the read rather than truncate it into an apparently complete page; see the [client guide](../longo-client/README.md).
Interaction, Context, Memory, Child work, Fork, configuration update and pause capabilities follow the actual profile. HTTP fabricates neither capability support nor approval outcomes.

| Route | Required permission | Original typed operation |
|---|---|---|
| `POST /v1/sessions/{sessionId}/turns/{turnId}/child-work` | `SUBMIT_CHILD` | `SessionHandle.submitChild` |
| `POST /v1/sessions/{sessionId}/turns/{turnId}/child-work/settlements` | `SETTLE_CHILD_WORK` | `SessionHandle.settleChildWork` |
| `GET /v1/sessions/{sessionId}/child-work/{originalCommandId}` | `READ` | `SessionHandle.childWork` |

Child read paths use the assigned original command ID, not the idempotency key. All reads continue checking current source permissions.

## Managed assembly and verification

The two Managed constructors accept an existing endpoint and explicit listener address. [Managed Service](../longo-service/README.md) injects the existing PG authority and CF driver.
These constructors, `SessionEndpoint`, `ManagementEndpoint` and `LocalSessionEndpoint` are first-party Host collaboration surfaces, not an application endpoint extension SPI. `SessionHttpServer.localV1` and the public authentication assembly contracts above remain available.
Optional management routes require a separate management authenticator and do not inherit business permissions. Closing HTTP does not close borrowed business or management resources.

```sh
./mvnw -B -ntp -pl services/longo-http -am test \
  -Dtest=SessionHttpServerTest,LocalSessionHttpV1Test,SessionHttpShutdownTest,SessionHttpRecoveryObservationIsolationTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```

Targeted tests use real loopback HTTP and deterministic models, covering original receipts after disconnection, queued/active cancellation, successor isolation, actual local Tools, fixed pages and materials, credential rotation/revocation, cross-domain isolation, original owner capacity and HTTP handler closure.
`SessionHttpRecoveryObservationIsolationTest` separately verifies the three-lane capacity. These tests do not replace actual remote-provider, durable-recovery or Managed deployment verification.

## Model progress preview

`GET /v1/sessions/{sessionId}/turns/{turnId}/model-progress` uses the original Bearer identity, `CFA-Command-Scope` and complete Turn target. Java's `SessionHandle.modelProgress(turn)` / `SessionClient.modelProgress(turn)` and App protocol `turn/modelProgress` consume the same typed observation. It is an ordinary observation request, consumes no control capacity and submits neither model calls nor business commands.

The response always contains `apiVersion: "1"` and original `turnRef`; `preview` is included only when available:

```json
{
  "apiVersion": "1",
  "turnRef": {
    "sessionRef": { "scope": "original-scope", "sessionId": "original-session" },
    "turnId": "original-turn"
  },
  "preview": {
    "observationId": "opaque-observation",
    "throughSequence": "8",
    "text": "累计展示前缀",
    "truncated": false,
    "observationClosed": false
  }
}
```

`throughSequence` is a decimal string within the current observation, not a durable cursor. `text` is a cumulative prefix; consumers replace the old value with the new snapshot. A new `observationId` denotes a new model observation. Text is capped at 65,536 UTF-16 code units and contains only OutputTextDelta. ProviderEvent and uncommitted ToolCallDelta do not enter this public view. `truncated` means incomplete display; `observationClosed` means only that observation ended. Final completion, failure, cancellation and effect knowledge still come from the original Turn / outputs / effects.

Managed Service rechecks current content-disclosure permissions on original Session, Turn and Tool sources before and after cache reads. Permission to read task state does not imply permission to read business-derived text; after resource revocation the response omits `preview`.
Original owner / READ permission failures still use the original error protocol. Consumers clear the old prefix when preview is absent or reading fails, and independently display original Turn state rather than treating cached text as ongoing disclosure authorization.

The default Local Session returns no preview after reading and authorizing the original Turn. See [Managed Service](../longo-service/README.md#default-model-progress) for Managed default assembly, capacity, retention and closure order.
