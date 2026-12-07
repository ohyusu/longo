# User-owned Research application: Local and Managed

English | [简体中文](README.zh.md)

This independent Maven project defines its own Agent, two READ tools and a DeepSeek model. It consumes public Longo artifacts and has no repository parent POM. `ResearchAgent` contains all business behavior. `ResearchManagedFactory` is a thin adapter to the public `ManagedApplicationFactory` contract; no Service source change or read/orders switch is needed.

The example searches a bounded immutable source catalog and reads its original contents and citation URI. Source URLs are never fetched. `search_sources` returns at most five matches; `read_source` returns one original source. It is intentionally a second ordinary application and provider, distinct from the packaged document lookup/OpenAI example.

The Local business example uses supported application entry points. The optional Managed deployment and verification drivers also use same-version internal codecs for exact material and evidence checks. These are first-party verification helpers, not application extension APIs.

For the first two turns in one Session, run the [embedded quickstart](../longo-example-harness/README.md) first. This Research example then separates application business code from its optional service deployment. Its Local driver performs one accepted Turn with a multi-request model/tool loop; those model requests are not separate conversational Turns.

The public [ManagedApplicationFactory](../../services/longo-service/src/main/java/io/github/ohyusu/longo/service/application/ManagedApplicationFactory.java) is a trusted application author in the deployment classpath. This example publishes static READ tools over resources whose complete contents are retained in the original definition. Session READ permission governs disclosure of those published resources; it does not authorize access to an arbitrary external database or private service. This READ example does not enable dynamic contributors, question interactions, WRITE tools or tool-driven run completion. A factory is not a sandbox or a remotely loaded plugin.

## Start with Local

The default POM compiles `ResearchAgent`, `ResearchSpec` and `ResearchLocalMain`. Its complete dependency graph is Local: it resolves no CF, Service, Client, Skills or PostgreSQL artifact. The business implementation and definition are shared with the optional Managed build.

Local requires **JDK 17+**. Use a matching `JAVA_HOME` for Maven and the application:

```sh
export JAVA_HOME=/absolute/path/to/jdk17-or-newer
export PATH="$JAVA_HOME/bin:$PATH"
```

Longo is a Developer Preview snapshot; these instructions do not assume Maven Central publication. From the Longo checkout, install only the public Local dependency graph and BOM:

```sh
./mvnw -B -ntp -pl :longo-bom,:longo-harness,:longo-deepseek -am install -DskipTests
```

This prepares artifacts; it is not test evidence. The following command builds a copy of this independent project outside the checkout and consumes its packaged JARs. It needs Python 3.10+, no database and no cloud credentials:

```sh
python3 scripts/verify_managed_application.py --local-only \
  --output /absolute/new/local-consumer \
  --java "$JAVA_HOME/bin/java" --maven "$PWD/mvnw"
```

The actual DeepSeek adapter talks to an owned loopback SSE fixture. The check requires three model requests, the two original search/read results and the original duplicate-submit identity. It validates the complete resolved Local graph instead of removing unwanted dependencies after a Managed build. Passing writes `"passed": true` and `"mode": "LOCAL_ONLY"` to `result.json`, plus exact commands, ordered JARs and digests under `evidence/` and `runtime/`. This is controlled protocol consumption, not live provider quality or cross-process recovery.

`--output` must be new and outside the checkout. Use `--maven-repository /absolute/path/to/installed-maven-repository` if artifacts were installed into an explicit repository. The script cleans up its owned provider and generated credential; it does not create a service or inspect database configuration.

For a manual application build, copy this example outside the checkout and run from that copy:

```sh
mvn -B -ntp clean package dependency:copy-dependencies -DincludeScope=runtime -Dmdep.prependGroupId=true -DoutputDirectory=runtime/lib
cp target/research-application-1.0.0.jar runtime/lib/io.github.ohyusu.longo.examples.research-application-1.0.0.jar
```

Run `example.research.ResearchLocalMain <definition-file> <model-credential-file> <prompt-file> <new-result-file>` with an explicit ordered classpath of those regular JARs. The driver checks that Service, CF and PostgreSQL classes are absent. Its handle uses the same typed Session API as Managed clients.

### Keep the Local owner for follow-up turns

[ResearchLocalMain](src/main/java/example/research/ResearchLocalMain.java) owns a `ResearchAgent` and one `HarnessAgent` in a try-with-resources scope. The Harness borrows the model and tools; `ResearchAgent.close()` closes its own DeepSeek model after the Harness owner closes. The example retains the original SUBMIT key and verifies its duplicate returns the same Turn. It does not reopen that Turn in a new process.

For another conversational Turn, keep the same owner and Session alive, wait for the previous Turn's terminal observation, and submit the new input with a new command key, as the embedded quickstart does. Do not construct a new Harness for every input and expect it to recover the prior authority. `SessionHandle.close()` detaches an observer; it neither closes the Session nor replenishes capacity. A Local owner admits at most 64 Sessions over its lifetime; the shared Session API defaults to 128 cumulative accepted Turns per Session and permits lower CREATE limits. Per-Turn execution budgets remain separate and are fixed at admission. See [Local lifetime budgets and ownership](../local-session-standalone/README.md#local-lifetime-budgets-and-ownership) for exact bounds and cleanup responsibilities.

The packaged Local check proves dependency isolation and the controlled protocol path. It does not measure a new user's time to first successful integration, live task quality or total model cost.

## Add Managed when recovery is required

Managed preparation and execution require **JDK 21+**, [the paired CompileFlow dependencies](../../integrations/compileflow/README.md), and an explicitly supplied PostgreSQL database for execution. Select a matching Java installation before preparing the artifacts. From the Longo checkout:

```sh
./mvnw -B -ntp -pl longo-bom -am install -DskipTests
./mvnw -B -ntp -Pcompileflow-durable \
  -pl services/longo-service,services/longo-client,models/longo-deepseek \
  -am install -DskipTests
```

In a fresh external copy of this example, select the explicit `managed` profile:

```sh
mvn -B -ntp -Pmanaged clean package dependency:copy-dependencies -DincludeScope=runtime -Dmdep.prependGroupId=true -DoutputDirectory=runtime/lib
cp target/research-application-1.0.0.jar runtime/lib/io.github.ohyusu.longo.examples.research-application-1.0.0.jar
```

This profile adds Service, Client and Skills and compiles the Managed and promotion entrypoints. The ordinary verification modes below select it automatically. Use separate fresh output directories for Local and Managed; `clean` removes stale compiled classes, while `runtime/lib` must also be new to avoid retaining dependencies from another profile.

- Prepare: `example.research.ResearchManagedMain prepare <definition-file> <new-bundle>`.
- Inspect without opening application resources: `example.research.ResearchManagedMain inspect <bundle>`.
- Explicit source migration: `example.research.ResearchManagedMain admin-install <install-config>`.
- Run HTTP and workers: `example.research.ResearchManagedMain serve <host-config>`.

Preparation uses the packaged application, never `target/classes`, and an exact ordered classpath rather than wildcard iteration. The verifier records both `local.classpath` and `managed.classpath`. Managed is still PREVIEW; the profile selects dependencies and entrypoints, not production qualification.

### Strong approval WRITE has a separate runtime boundary

Selecting `managed` for this READ application does not enable approval-driven business writes. The same public `ManagedApplicationFactory` supports explicit `BusinessWrite` declarations and original `ManagedBusinessAdapter` instances. `ManagedApplications.businessAssembly` installs them in `PostgresManagedBusinessRuntime` with a `pg-session` profile declaring `BUSINESS_OPERATIONS`, independently ACTIVE runtime qualification and the original fixed resource and receipt contracts. See the [business WRITE consumer](../campaign-publish-consumer/MANAGED.md) for that separate application.

[PostgresDurableAgentApplication.requireManagedRuntime](../../integrations/compileflow/longo-durable/src/main/java/io/github/ohyusu/longo/durable/postgres/PostgresDurableAgentApplication.java) requires the runtime selected by the original profile: Business, Workspace or the fixed Refund reference. It checks the exact Session binding, protected material store, interaction material owner and effect disclosure owner. Adding `EffectKind.WRITE` alone grants none of these contracts. The business target must atomically bind the actual mutation and permanent original receipt; its existing Operations proof resolver queries that receipt without another WRITE. This Research example and its verification remain limited to their stated READ path and do not grant production qualification.

## Definition and host configuration

The application definition is strict JSON with schema `cfa.research-agent/v1`:

```json
{
  "schema": "cfa.research-agent/v1",
  "definitionVersion": "research-v1",
  "instructions": "Use the published sources and preserve their citation URIs.",
  "model": {
    "endpointUri": "https://api.deepseek.com/v1",
    "endpointAuthorityId": "deepseek",
    "accountId": "my-account",
    "modelId": "YOUR_SUPPORTED_MODEL",
    "credentialAuthorityId": "host-secrets",
    "credentialLogicalId": "research-model"
  },
  "modelResponseWindowMillis": "30000",
  "toolTimeoutMillis": "10000",
  "sources": {
    "policy": {"title": "Retention policy", "uri": "https://example.org/policy", "text": "The retention period is 30 days."}
  }
}
```

The data is retained exactly in the Release along with the factory artifact, complete ordered runtime JAR closure and declared model/tool behavior. Preparation calls only `describe`; no secret is needed and no model client is opened. `open` is called only after the original closure and declaration match the installed application. Source definitions are limited to 1 MiB and 1–128 sources; this author supports at most 16 static READ tools and 16 published resources. The model's exact runtime class, id and capabilities and each tool's complete spec, effect and timeout are checked during opening.

The current host schema is `cfa.managed-read-host/v1`. It requires `mode: "PREVIEW"`, source scope and execution scope, PostgreSQL source configuration, inbox/material encryption keys, exact prepared release bundles, default release, independent business/management authentication and loopback listen address. Each release config contains `credentials: [{"authorityId":"host-secrets","logicalId":"research-model","secret":{"env":"RESEARCH_MODEL_KEY"}}]`. The logical reference must match that Release exactly; unknown or extra references are rejected. Secrets can come from environment variables or private regular files and never belong in the definition or Release.

To enable Session updates and Turn pause controls for newly created Sessions, add `"sessionControls":{"maxSessionUpdates":"8","maxSessionPauseCauses":"8"}`. Both fields are required canonical unsigned decimal strings; updates accept 0–65536 and cumulative pause causes accept 0–1024. A positive value independently declares `SESSION_UPDATES` or `TURN_PAUSE`; zero leaves that capability undeclared. Both values cannot be zero: omit `sessionControls` when neither capability is needed. Existing Sessions retain their original CREATE profile; changing host configuration does not upgrade them or grant production qualification. Pause and resume also require their corresponding business authentication permissions.

The same schema accepts optional `sessionForks` and `children` declarations. Fork bounds enable `SESSION_FORKS` independently of Session controls. A Child declaration uses the `serve-children` entry. Optional Session controls and Fork bounds apply only to the parent; each target separately declares Publication and one update for its initial configuration, which follow-up goals must reuse unchanged. Every present declaration has a closed shape and explicit bounds; an omitted parent declaration adds no parent capability.

The verifier writes a complete working host-config example using generated credentials. `admin-install` accepts a separate `cfa.managed-read-install/v1` file with `schema` and `source` only. It applies the existing migrations to a database explicitly supplied by the deployment; it neither creates databases/roles nor runs as part of `serve`.

The Managed host owns a bounded source connection pool (16 maximum, two idle, three-second borrow timeout). Physical connections retain the three-second connect and 20-second socket timeouts. Applications borrow this source; the host closes it after its HTTP server, workers and application resources. Administrative installation owns and closes its separate pool.

The application factory is trusted application code, not a sandbox. Its constructor/`describe` must be free of I/O; it must clean partially opened resources if `open` fails. A successful `Instance` gives the service one explicit cleanup owner. Session-owner READ authorizes the complete published resources in this Research example. For protected online business resources, the same public author contract requires explicit resource declarations, trusted callbacks and current target authority; see the [enterprise READ consumer](../enterprise-read-standalone/README.md).

## Independent verification

```sh
LONGO_PACKAGE_TEST_URL=jdbc:postgresql://127.0.0.1:PORT/ISOLATED_DATABASE \
LONGO_PACKAGE_TEST_USER=SOURCE_LOGIN \
LONGO_PACKAGE_TEST_PASSWORD=... \
python3 scripts/verify_managed_application.py --output /absolute/new/external-directory \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql
```

The script owns its output directory, provider fixture and application processes; PostgreSQL lifecycle belongs to the caller. It builds the independent POM outside the checkout, checks exact JAR sources, proves preparation/invalid closure do not contact the provider, and runs the same Research business code through Local and Managed. The actual DeepSeek adapter receives three SSE responses in each mode; the fixture checks original tool-call IDs and both original catalog results in subsequent requests. Managed then restarts in a fresh JVM and recovers the original CREATE/SUBMIT receipts and exact output material without another provider call or native Run. An undeclared credential fails before Session admission.

This is a controlled protocol and application-consumption oracle. It does not measure live model task quality, grant production qualification, claim WRITE authority or prove binary-upgrade compatibility. PREVIEW remains explicit.

## Managed pause and restart verification

After installing the current artifacts above, supply a fresh isolated loopback PostgreSQL database through `LONGO_PACKAGE_TEST_URL`, `LONGO_PACKAGE_TEST_USER` and `LONGO_PACKAGE_TEST_PASSWORD`. Keep the password in the environment; the command takes no database secret. Use a JDK installation containing `java`, `javac` and `jar` (JDK 21 or later for the Managed host):

```sh
export LONGO_PACKAGE_TEST_URL=jdbc:postgresql://127.0.0.1:PORT/ISOLATED_DATABASE
export LONGO_PACKAGE_TEST_USER=SOURCE_LOGIN
# Set LONGO_PACKAGE_TEST_PASSWORD in the environment before running.
python3 scripts/verify_managed_application.py --pause-only \
  --output /absolute/new/external-pause-directory \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql \
  --maven-repository /absolute/path/to/installed-maven-repository
```

`--output` must be new and outside the checkout; `--maven-repository` is optional when the installed artifacts are in Maven's configured repository. The verifier applies source migrations but does not create or stop PostgreSQL. It owns and stops its provider fixture and service processes.

This mode builds the original Research application from its independent POM and declares Session updates and Turn pause controls before creating the Session. It holds the second provider response after the first actual Tool has completed, submits eight concurrent requests with one pause key and a second distinct cause, then lets the admitted response settle into PAUSED. Three distinct service JVMs use the same Release bundle, database and encryption keys: the second removes the original actor's RESUME permission and must reject release while reads remain allowed; the third restores the grant and releases each original cause. Releasing only the first must leave the Turn paused. This checks permission changes applied at restart, not live permission reload.

The HTTP consumer is compiled separately and runs from its own JAR with exactly four dependency JARs: API, Protocol, Client and Protocol's declared Jackson Core dependency. Its environment contains only the HTTP business token in addition to basic process settings; it receives no database credentials, model credentials or host encryption keys. It persists the original canonical CREATE/SUBMIT/pause/release receipts, reconstructs their identities in later client JVMs, and verifies their bytes against authenticated command reads. The verifier independently compares those bytes to the source database and checks native holds, settled ordinary leases and all Tool dispatch attempts. The required final counts are one Session, one Turn, one native Run, three model calls and two Tool dispatches.

Results and exact commands are written to `result.json` and `evidence/`, including client receipts, source snapshots, provider observations and JAR hashes. Passing is determined by that run's result. The real DeepSeek adapter consumes controlled SSE responses; this verifies protocol, application behavior and pause recovery, not live model quality or production qualification.


## Managed effect review and crash recovery

With the same explicit PostgreSQL environment variables and a fresh isolated database, run from the Longo checkout:

```sh
python3 scripts/verify_managed_application.py --review-only \
  --output /absolute/new/external-review-directory \
  --java "$JAVA_HOME/bin/java" --maven /absolute/path/to/longo/mvnw \
  --psql psql --maven-repository /absolute/path/to/installed-maven-repository
```

The repository must contain the matching Longo BOM as well as the installed application/service dependencies.
The verifier holds the second real provider response, marks its original begun native effect for review through
the existing native API, and checks public `BLOCKED/EFFECT_REVIEW_REQUIRED`. It kills only its own first service
process group, confirms exit, discards that held response, and starts a second service JVM against the same store.
Original receipts, fixed snapshot pages and complete event prefixes must survive without another dispatch.
An explicit audited `FAIL_RUN` then ends the original Turn as `FAILED`; it asserts neither non-execution nor rollback.

The public consumer still has only the four client dependencies and its HTTP token. A separate private verifier
driver owns the test fault/operator authority; it creates no runtime and changes native state only through the
existing API. Read-only SQL matches public events to the original stored fact positions: a current read cut can
be later than the review event it covers.

The controlled crash-recovery case requires one original Session, Turn and Run, without duplicate Tool dispatch. It does not qualify production deployment or live model quality.

## Sustained observation verification

Use the same environment and a fresh isolated database as the pause verifier, then run:

```sh
python3 scripts/verify_managed_application.py --observation-only \
  --output /absolute/new/external-observation-directory \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql \
  --maven-repository /absolute/path/to/installed-maven-repository
```

The independent four-dependency HTTP client submits 40 Turns across two Sessions, with concurrent observers and 160 reads. It retains 32 explicit snapshots, verifies that a 33rd is rejected while ordinary Turn reads still work, and compares the original output/effect pages after control changes and a fresh service JVM. Ordinary Turn collections consume no snapshot slots or per-read retained rows. The exercise has a 240-second limit; saved cursors retain their original 300-second expiry. Expected business calls are 120 provider calls and 80 Tool dispatches. A separate read-only phase must leave authority facts and retained material roots unchanged.

Collection cursors are opaque, authenticated and retain their original expiry. Unsupported or invalid cursors are refused through the observation error boundary; a client must not manufacture or upgrade a cursor.

The client writes bounded API and phase timing records with safe error classifications. Optional `--observation-runtime-manifest` selects the hash-checked runtime used by the recorded verification; omitting it keeps the default Maven build. Use a new output directory and validation database for each new run, and retain the original workload and deadlines.

## Reviewed Skill promotion and execution revocation

The reviewed-Skill entrypoint is `SkillPromotionHost`, with `SkillPromotionMaterials` for immutable capture and `SkillPromotionClient` for public HTTP consumption. It composes explicit `REVIEWED_SKILLS`, `SESSION_UPDATES` and `TURN_PAUSE` capabilities over the original READ profile. The ordinary `ResearchManagedMain serve` PREVIEW configuration does not enable reviewed Skills.

The Java integration follows this sequence:

1. Capture declared package roots with `SkillSnapshot.capture`, then retain `SkillSnapshotCodec` manifest bytes and every referenced chunk. `SkillReview` fixes that snapshot, review policy, loader artifact/ABI and measured runtime; its findings need actual review evidence. A Host's independent-author declaration is not proof that text was never copied from a model. Known Session/Memory-derived origins are unsupported here.
2. Pass `new SkillPublicationInputs(snapshot, policy, review, evidence)` to `ManagedApplications.prepare(factory, definition, inputs)` and write the returned bundle. On restart, use `load(factory, bundle)` and `open(prepared, factory, credentials, scope)`; keep each returned `Opened` owner alive until workers stop. Loading restores original package bytes, including after the authoring directory changes or disappears.
3. The trusted first-party Host uses `RegisteredManagedExecutionHost.createReviewed(...)` with the original publications, execution domain, material scope, actual `MeasuredRuntime`, a trusted `RuntimeQualificationReader`, and exact Release-to-compatibility/deployment-evidence maps. Each ACTIVE qualification must cover the same deployment evidence; the profile's `qualificationRef` is that evidence digest. Neither a review nor `deploymentEvidence(...)` grants qualification by itself. The default `create(...)` rejects this reviewed-Skill path.
4. Through `ManagementClient`, read `policy()` and use `replacePolicy(new ReleaseAdmissionPolicyUpdate(expectedRevision, releaseRef, admittedReleases), originalKey)` to promote or roll back. New Sessions select the default; existing Sessions retain their original Release. Emergency withdrawal uses `executionEligibility(releaseRef)` followed by `revokeExecution(new ReleaseExecutionRevocationRequest(expectedExecutionRevision, releaseRef), originalKey)`. Revocation has its own permission and revision and cannot be undone by changing publication policy. Retain the original request/key; an `Unconfirmed` reply requires `command(originalKey)` recovery, not a new command identity.

After installing current artifacts, use the database environment variables from the verification instructions above. Each invocation below requires its **own fresh isolated database** and new external output directory:

```sh
python3 scripts/verify_skill_promotion.py --smoke-only \
  --output /absolute/new/skill-smoke \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql

# Select a different fresh database before the full run.
python3 scripts/verify_skill_promotion.py \
  --output /absolute/new/skill-full \
  --java "$JAVA_HOME/bin/java" --maven mvn --psql psql
```

Both accept `--maven-repository` for installed artifacts. The script owns application/provider processes, applies source migrations and leaves PostgreSQL lifecycle to the caller. Smoke targets R1 → R2 → R1 and an original-Session follow-up (8 provider requests, 4 READ entries). Full adds queued and already-sent response revocation, lost-ACK original-key recovery, permission separation and fresh-JVM identity recovery (10 provider requests, 4 READ entries). Re-admitting a permanently revoked Release is a known 409 RELEASE_ALREADY_REVOKED / NOT_ACCEPTED_THIS_ATTEMPT refusal for the original key.

The fixture issues only `INTEGRATION_TEST_ONLY` qualification for an explicitly checked clean deployment and controlled SSE provider. It does not grant production qualification, WRITE authority, live model-quality evidence or mixed-writer online-upgrade compatibility. A stopped-cutover deployment additionally needs trusted owner-exit evidence; this verifier does not qualify that topology.
