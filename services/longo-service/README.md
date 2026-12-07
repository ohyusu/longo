# Longo Service

English | [简体中文](README.zh.md)

This first-party preview composes explicitly registered tenant/application execution domains over `PostgresDurableAgentApplication` and the shared `SessionHttpServer`. Each domain has its own dedicated database, persistent encryption key and existing CF-backed worker. Requests authenticate before fixed routing; every authority call checks current permission and service lifecycle again.

A trusted application implements `ManagedServiceBootstrap.create(Path)`. It reads the local configuration, opens its data sources and model/tool resources, validates and registers its formal releases, and returns `ManagedServiceLaunch`. The launch's `resources` owner closes those borrowed resources after HTTP and service shutdown. If bootstrap fails before returning, bootstrap owns its partial cleanup.

The named entry requires Java 21 or later and an application Bootstrap on its classpath. The following illustrates the extension SPI: `com.example.orders.OrdersBootstrap` is a placeholder, not a shipped runnable class. For the first-party application assembly, see the [Managed packaging guide](../../packaging/managed/README.md). Independently compiled consumer examples and their database prerequisites are linked below.

```sh
java -cp "$LONGO_CLASSPATH" io.github.ohyusu.longo.service.ManagedServiceMain \
  com.example.orders.OrdersBootstrap /etc/longo/orders.json
```

The bootstrap class is a trusted local classpath entry, never a URL or a class selected by request data. The startup line is `READY http://host:port`. Configuration errors and shutdown failures do not print credentials, JDBC strings or provider exception messages. Deployment-specific secrets and authentication rotation remain the bootstrap's responsibility; `SessionRequestAuthenticator` is invoked again for current authority checks.

A launch uses the following actual assembly:

```java
PublishedRelease publication = PublishedRelease.of(manifestBytes, closureBytes, deployment);
ManagedReleaseCatalog releases = ManagedReleaseCatalog.of(List.of(publication));
// Use publication.releaseRef() as the SessionContractSettings defaultReleaseRef,
// and releases as both its SessionReleaseCatalog and ManagedDomain deployment source.
ManagedDomain domain = ManagedDomain.of(domainKey, executionScope, dataSource, persistentInboxKey,
    releases, applicationArtifactDigest, applicationSettings, sessionSettings, configureCf);
return new ManagedServiceLaunch(List.of(domain), 64, authenticator, bindAddress, 8, 256, resourceOwner);
```

The formal release digest covers the exact canonical manifest. Its separate runtime binding is calculated from the actual deployment. Publication validates every retained Blob and artifact/codec/resource/credential reference, ordered classpath and declared entrypoints. It does not establish runtime compatibility qualification or grant a pg-session guarantee. The registered execution host supports bounded READ tools and `BUSINESS_OPERATIONS` over exact published business adapters. The separate first-party `PG_REFUND_EXACT` reference branch retains its fixed SQL/schema, approval, native adoption and original target receipt chain; running that reference does not certify a production Host or SQL role deployment.

`ManagedServiceBootstrap` composes trusted service resources. Application authors use `ManagedApplicationFactory` for bounded READ tools and approved business writes: `BusinessWrite` declares the fixed online resource, permanent receipt namespace and adapter implementation; `Instance` supplies the exact original adapters. `ManagedApplications.businessAssembly` selects `RegisteredManagedExecutionHost.createBusiness` and `PostgresManagedBusinessRuntime` with independently ACTIVE qualification for the measured runtime and original deployment. The adapter must atomically bind its target mutation and original permanent receipt; Longo does not create that target guarantee. Current publication refuses business writes combined with Context, Child, reviewed Skills or an explicit managed-model accounting declaration. See the [READ application](../../examples/managed-application-standalone/README.md), [business WRITE consumer](../../examples/campaign-publish-consumer/MANAGED.md) and [current author/runtime matrix](../../docs/reference/CAPABILITY_COMPOSITION.md#5-host-configuration).

A trusted bootstrap can call `ManagedAgentService.operations` for an already registered domain and mount its returned gate through `DurableOperationsHttpHandler` behind existing enterprise authentication. Applications directly holding the original Durable Host can also construct `DurableAgentOperations` from that Host. For the business assembly, `ManagedApplications.businessProofs` supplies the original adapter's receipt query to this same Operations gate. The [original-operation recovery guide](../../docs/reference/DURABLE_OPERATIONS.md) contains a complete mounting class, separate status/payload/reconciliation permissions, exact-version proof selection and same-request response recovery. This borrowed entry queries the original target receipt and accepts no client-supplied actor or result; recovery does not dispatch a replacement business WRITE.

Shutdown stops HTTP, closes owned applications without sending business cancellation commands, then closes bootstrap resources. Programmatic `drain()` closes new writes while retaining reads and persistent work for restart. Registry and worker limits are host configuration bounds, not new protocol guarantees. Schema installation is an explicit deployment operation, not a request-time action; the application requires the existing CF, durable agent and Session schemas.

The independent consumer suite exercises the named Main through real HTTP and SQL, resource-owner shutdown, original-key races, response loss, JVM restart, fixed snapshot pages, credential rotation and queued/active cancellation. A separate direct recovery case checks current stable-principal permissions and batch fairness on the original Runs; it does not use HTTP and requires a third dedicated database. Follow the [consumer commands and prerequisites](../../testing/conformance/longo-durable-conformance/MANAGED_SERVICE.md) against the candidate runtime. Those checks do not replace deployment qualification.

Typed `AgentClient`/borrowed `SessionHandle` provides strict observation readers, fixed multi-page projections, cursor expiry and explicit recovery of lost read caches. Its independent consumer compiles against API/Protocol/Client only and runs with Protocol's declared jackson-core dependency. Use the consumer suite to verify service JVM replacement and actual SQL observations; see the [client API guide](../longo-client/README.md).

Interaction routes now support exact approval views, independent approver authorization, original-key response lookup and native Wait adoption. The managed refund consumer covers read → proposal → approval → write, unknown commit confirmation, original-receipt reconciliation and forced-process restart. Effects retain adopted READ/WRITE facts at fixed cuts; coverage remains PARTIAL, so empty results never prove absence. Run the current consumers for the selected candidate and record their exact scope. Full profile, measured Java runtime qualification and production readiness remain separate gates.

Read-only execution is not a disclosure grant. `SessionContractSettings` defaults to denying disclosure of tool-derived data. A trusted bootstrap must explicitly supply `EffectDisclosure.ownerAuthorizedReads` for resources whose data is fully governed by current Session-owner READ; each grant pins the exact published Release, tool binding, resource slot/contract and credential slot. Separately protected target resources use their current target authorization instead. The first-party refund runtime requires the original frozen SessionBinding and a Host `readTarget` selector over the verified original ToolCall; it checks the actual viewer, without borrowing executor permissions. An unsupported or invalid selector hides the derived data without changing the original execution result.

READ provenance is retained in the existing private material store and never grants public access to its source materials. Effects, output pages, content, direct results and history share the current disclosure check. The managed disclosure policy version participates in view identity, so snapshots produced under the former policy cannot bypass stricter READ checks. The READ-only consumer exercises these disclosure boundaries through V1/V2 entry points; production qualification must be established for the actual deployment.

## Default model progress

`ManagedAgentService.assemble` owns a bounded transient model-text observation for each fixed domain.
The application author needs no additional worker, store, observer configuration or HTTP mount.
The assembly supplies its delivery only to model bindings without an explicit observer, preserving the
original Model executor, Tool bindings, Harness generation, registration and semantic deployment identity.
An author-supplied observer retains its original ownership; that custom binding does not implicitly mirror
its observations into the service's default preview.

Read the current Turn through `SessionHandle.modelProgress(turn)`, the HTTP
`GET /v1/sessions/{sessionId}/turns/{turnId}/model-progress` route, or App method `turn/modelProgress`.
Each successful observation identifies the original Turn. Its optional preview contains an opaque
observation ID, a decimal-string sequence, cumulative text, a truncation flag and an observation-closed flag.
[The HTTP guide](../longo-http/README.md#model-progress-preview) describes the exact wire shape.

The default owner keeps at most 64 Run previews and 65,536 UTF-16 code units per text prefix.
Closed previews stop being readable after 60 seconds; the next read or delivery removes expired entries.
When capacity is needed, closed previews are evicted before active previews.
Active previews are not displaced to admit another observer. A saturated delivery refuses observation,
without blocking execution or control. Reads do not extend retention. The delivery uses one bounded worker;
model callbacks update bounded memory and never query the Session database for individual fragments.
Service shutdown closes this observer after the domain application and discards its remaining display state.

Every preview read uses the original Turn owner and current READ permission. It also checks the same
retained source-content disclosure policy as outputs and history both before and after copying the preview.
Revoking access to an online business resource hides already-buffered and later derived text while the
payload-blind Turn status can remain readable. Missing preview and read errors require consumers to clear
their prior display prefix; neither action cancels or restarts the original model.

Only OutputTextDelta becomes public preview text. Provider metadata and uncommitted tool arguments remain
outside this view. Observation closure, truncation, eviction, disconnect and process replacement establish
no final execution outcome. The authoritative Turn, adopted outputs, original command receipt and native
effects remain the result and recovery surfaces. There is no progress journal, replay cursor or new
admission ledger.

The independent `example.enterprise.ManagedProgressVerification` and
`example.enterprise.ManagedProgressDisclosureVerification` consumers in
[enterprise-read-standalone](../../examples/enterprise-read-standalone/) exercise the public
prepare/install/launch/assemble path against owned PostgreSQL and HTTP fixtures. The second performs a
real online report read, keeps the next model pending, revokes the source permission and checks that cached
and later preview text disappear while original status remains readable. Their controlled results are
behavioral acceptance evidence; production qualification remains a separate Host deployment decision.
