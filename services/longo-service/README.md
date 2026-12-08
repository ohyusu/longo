# Longo Service

English | [简体中文](README.zh.md)

Longo Service hosts Managed Sessions over HTTP. It assembles `PostgresDurableAgentApplication` with the shared `SessionHttpServer`. Register each tenant/application domain explicitly, with its own database, persistent encryption key and CompileFlow workers. Requests authenticate before routing; current permissions and service lifecycle are checked again at the authority boundary.

For a runnable application, start with the [Managed application example](../../examples/managed-application-standalone/README.md) or [installation guide](../../packaging/managed/README.md).

## Start a service

Use Java 21 or later and [build the paired CompileFlow dependencies](../../integrations/compileflow/README.md). Install the required CompileFlow, Durable Agent and Session schemas explicitly before serving requests.

A trusted application implements `ManagedServiceBootstrap.create(Path)` to load its local configuration, open the data source and model/tool resources, validate releases and return a `ManagedServiceLaunch`. Put that Bootstrap on the local classpath. The example class below is an application-defined placeholder, not a class shipped with Longo:

```sh
java -cp "$LONGO_CLASSPATH" io.github.ohyusu.longo.service.ManagedServiceMain \
  com.example.orders.OrdersBootstrap /etc/longo/orders.json
```

The service prints `READY http://host:port` after starting the workers and HTTP listener. Bootstrap class selection is trusted local configuration, never a request-supplied class or URL. Startup and shutdown diagnostics omit credentials, JDBC URLs and raw provider errors. The application manages secrets and credential rotation; the authenticator checks current identity and permission.

Example launch assembly:

```java
PublishedRelease publication = PublishedRelease.of(manifestBytes, closureBytes, deployment);
ManagedReleaseCatalog releases = ManagedReleaseCatalog.of(List.of(publication));
// Use publication.releaseRef() as the SessionContractSettings defaultReleaseRef,
// and releases as both its SessionReleaseCatalog and ManagedDomain deployment source.
ManagedDomain domain = ManagedDomain.of(domainKey, executionScope, dataSource, persistentInboxKey,
    releases, applicationArtifactDigest, applicationSettings, sessionSettings, configureCf);
return new ManagedServiceLaunch(List.of(domain), 64, authenticator, bindAddress, 8, 256, resourceOwner);
```

The launch validates domain capacity (1–1024), HTTP workers (1–256) and pending-request capacity (1–65536). These are configuration bounds, not performance guarantees. The sample uses a capacity of 64 domains, 8 HTTP workers and 256 pending requests. Duplicate routes, execution scopes, DataSource identities or encryption-key fingerprints are rejected. Distinct DataSource objects alone do not prove database isolation; provision a separate database for each domain. Management routes require an explicitly separate authenticator and enabled management configuration.

## Register an application release

`PublishedRelease` binds the canonical release manifest and the actual deployment's separate runtime binding. Publication checks retained blobs, artifact/codec/resource/credential references, ordered classpath and entrypoints. It does not grant measured runtime or database qualification.

Use `ManagedApplicationFactory` to define bounded READ tools or approved business operations. A `BusinessWrite` declaration identifies the online resource, permanent receipt namespace and adapter implementation. Its `Instance` supplies the original adapter. `ManagedApplications.businessAssembly` selects `RegisteredManagedExecutionHost.createBusiness` and `PostgresManagedBusinessRuntime`; measured runtime and original deployment must have the required independent ACTIVE qualification.

The target adapter must commit its business mutation and permanent original receipt atomically. Longo cannot supply that guarantee for an arbitrary target system. Current publication rejects business writes combined with Context, Child, reviewed Skills or explicit managed-model accounting. The first-party PG_REFUND_EXACT reference uses fixed SQL/schema, approval and target receipt recovery; validate production database roles and deployment separately.

See the [READ application](../../examples/managed-application-standalone/README.md), [business WRITE example](../../examples/campaign-publish-consumer/MANAGED.md) and [supported combinations](../../docs/reference/CAPABILITY_COMPOSITION.md#5-host-configuration).

## Access, recovery and shutdown

An authorized Bootstrap can obtain `ManagedAgentService.operations` for a registered domain and mount `DurableOperationsHttpHandler` behind enterprise authentication. An application holding the original Durable Host can use `DurableAgentOperations` directly. For business assembly, `ManagedApplications.businessProofs` supplies the original adapter's receipt query. The [business recovery operations guide](../../docs/reference/DURABLE_OPERATIONS.md) shows the mounting class, separate status/payload/reconciliation permissions, historical proof selection and same-request recovery. Do not accept client-supplied actor or result as authority; reconciliation queries the original operation and does not dispatch a replacement write.

`drain()` closes the new-write gate and stops workers without issuing business cancellation. Reads remain available and previously authorized admission may still finish. `start()` can restart a drained service. Main shutdown closes HTTP, then owned applications, then the Bootstrap resource owner. If borrower shutdown cannot be confirmed, it reports failure and retains the live dependencies rather than closing them prematurely. Bootstrap itself must clean partial resources if creation fails before returning a launch.

Use the typed `AgentClient` and borrowed `SessionHandle` to read fixed pages, handle expired cursors and recover an explicitly lost read cache. The independent client compiles against API/Protocol/Client and uses the Protocol module's jackson-core dependency at runtime. See the [Client API guide](../longo-client/README.md).

Interaction routes expose exact approval content, separate approver authorization, original-key response lookup and native Wait adoption. The Managed refund example exercises READ → proposal → approval → WRITE, lost commit confirmation and original-receipt recovery. Effect views retain adopted READ/WRITE facts at a fixed cut, but coverage is PARTIAL. An empty result does not establish that no external effect occurred.

## Disclose tool-derived data

Permission to execute a READ tool is not permission to disclose its result. By default, `SessionContractSettings` denies disclosure of tool-derived content.

If the source data is fully governed by the current Session owner's READ permission, the trusted Bootstrap can explicitly configure `EffectDisclosure.ownerAuthorizedReads`. Each grant pins the published release, tool binding, resource slot and contract, and credential slot. Otherwise check current permission on the target resource. The first-party refund runtime uses the original frozen SessionBinding and the Host's `readTarget` selector for the verified ToolCall; it checks the actual viewer, not the executor's permissions. Unsupported or invalid selectors hide the derived content without changing the execution result.

READ provenance remains in the private material store. It does not authorize access to the source material. Effects, output pages, content, direct results and history enforce the current disclosure policy. Policy version participates in view identity, preventing older snapshots from bypassing stricter READ checks.

## Default model progress

`ManagedAgentService.assemble` creates a bounded in-memory model preview for each domain. No additional execution domain, database, or manually configured observer or HTTP mount is needed. The default delivery is attached only to model bindings without an explicit observer. It preserves the original execution and deployment identity; custom observers retain their own ownership and do not automatically mirror text to the default preview.

Read `SessionHandle.modelProgress(turn)`, HTTP `GET /v1/sessions/{sessionId}/turns/{turnId}/model-progress`, or App `turn/modelProgress`. A successful observation identifies the original Turn. Its optional preview contains an opaque observation ID, decimal-string sequence, cumulative text, truncation and closure flags. See [wire format](../longo-http/README.md#model-progress-preview).

| Preview limit per domain | Value |
|---|---|
| Retained Run previews | 64 |
| Text prefix | 65,536 UTF-16 code units |
| Closed preview retention | 60 seconds |

Reads do not extend retention. The next read or delivery removes expired closed previews; when full, a closed preview may be evicted. Active previews are never evicted to admit another Run. If all slots are active, observation is refused without blocking execution or control. The bounded delivery uses one worker and does not query the Session database for each fragment. After the domain application closes, close its observer and discard remaining display state.

Only OutputTextDelta becomes preview text. Provider metadata and uncommitted tool arguments are excluded. Check original Turn ownership, current READ and source-content disclosure before and after copying the preview. Revoking target resource access hides cached and later derived text while payload-free Turn status can remain readable. Clear the previous preview on a missing value or read error; this does not cancel or restart the model. Closure, truncation, eviction or restart is not a terminal execution result. Read the actual Turn, adopted output, original command receipt and effects for execution and recovery.

## Verify a deployment

Use the [Managed consumer test instructions](../../testing/conformance/longo-durable-conformance/MANAGED_SERVICE.md). The READ suite uses two dedicated databases for its independent HTTP service, plus separate control-recovery and observation databases. It covers Main lifecycle, command receipts, same-key races, lost responses, JVM replacement, fixed pages, credential rotation and cancellation. The direct control test verifies current authorization and batch fairness on original Runs, not HTTP recovery.

The [enterprise-read example](../../examples/enterprise-read-standalone/README.md) includes `example.enterprise.ManagedProgressVerification` and `example.enterprise.ManagedProgressDisclosureVerification`. They use the public prepare/install/launch/assemble path with dedicated PostgreSQL and controlled HTTP fixtures. The latter reads a report, keeps the next model pending, revokes source permission and checks that cached and later preview text disappear while status remains readable.

The READ consumer also checks disclosure through V1/V2 entry points. Run the relevant consumers against the actual candidate. Their controlled scenarios test service behavior, not real model quality or production qualification.
