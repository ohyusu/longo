# Managed Child: public authoring entry point and HTTP consumer

English | [简体中文](README.zh.md)

This standalone application prepares the original parent/target Releases using public `ManagedApplications`, runs them through the existing Managed Service and uses `AgentClient` to exercise a parent-child chain: child goal 1 is admitted while the parent Turn is busy; `child_collect` awaits delivery from the original child Turn and adopts it in a subsequent Step; the same link admits goal 2; the parent Turn finishes after adopting both original results. Target Session CREATE, independent RunLimits UPDATE and first SUBMIT belong to one transaction. Follow-up submits an independent child Run through the original Session/configuration.

The Provider is the controlled HTTP peer in this directory. It checks actual requests, original Run/ToolCall/goal and actual inputs to both collect calls, returning text in fixed phases. It verifies the protocol and provenance chain, not model quality or task generalization.

This example verifies adoption of two goals and INITIALIZE/RESTORE. Recovery of original identities must not create additional commands or model calls. Production qualification requires independent verification.

## Current capability boundaries

The public Child target is currently a single-level child task. A target must be an independent Session/configuration authority; it cannot declare further Child Session/goal allowances or have independent Memory or Context configuration. Parent and child are connected by original delivery, `child_collect` and adoption evidence in a later Step. The target does not inherit parent Agent Memory/Context, and there is no public guarantee of a recursive subagent tree. This is the actual validation scope of `PostgresChildTarget`.

The two goals here execute sequentially and reuse one link. This does not prove two children can be pending concurrently. Multiple concurrent children, lost ACK after submission, crash before adoption and late results after cancellation are verified by separate real PostgreSQL conformance fixtures; bind results to artifacts and logs of the actual run, rather than inferring them from this example's success.

## Install independent JARs

The Client and `host/` have separate POMs without the repository parent. Client depends only on Client/Jackson; Host uses the public authoring entry point supplied by Service. Install CF/Longo artifacts from the same version in the selected Maven repository (see the [paired dependency guide](../../integrations/compileflow/README.md)), then build each:

```sh
mvn -Dmaven.repo.local="$LONGO_CHILD_M2" package dependency:copy-dependencies
mvn -f host/pom.xml -Dmaven.repo.local="$LONGO_CHILD_M2" package dependency:copy-dependencies
```

Save a fixed ordered JAR-only classpath for each application: its application JAR first, followed by the POM's dependency JARs. These are denoted by `$LONGO_CHILD_CLIENT_CP` and `$LONGO_CHILD_HOST_CP` below. Do not replace, add or rebuild these JARs after Release preparation; restart with the original classpath contents. `target/classes`, test classpaths and temporary overriding classes are not runtime inputs.

## Provider and application definitions

First create the dedicated control directory and private token file for this run. Peer configuration follows; `evidenceDirectory` must not exist yet:

```json
{"schema":"example.child-model-peer/1","port":0,"credentialFile":"/absolute/private/model-token","evidenceDirectory":"/absolute/new/peer-evidence","controlDirectory":"/absolute/control"}
```

```sh
python3 host/tools/child_model_peer.py /absolute/peer.json
```

Read the actual endpoint from `peer-evidence/ready.json` and save parent and target definitions separately. They contain application data only, not class, plugin or permission selection:

```json
{"schema":"example.managed-child-definition/1","role":"parent","endpoint":"http://127.0.0.1:PORT/generate"}
```

```json
{"schema":"example.managed-child-definition/1","role":"target","endpoint":"http://127.0.0.1:PORT/generate"}
```

The first argument of the public authoring entry is the control directory. Explicitly call `prepare-children` for parent preparation; ordinary targets use `prepare`:

```sh
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control prepare-children /absolute/parent.json /absolute/new/parent-bundle
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control prepare /absolute/target.json /absolute/new/target-bundle
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control inspect /absolute/new/parent-bundle
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control open-check /absolute/new/parent-bundle /absolute/private/model-token
```

`open-check` only verifies the original bundle, current application JAR and resource open/close of the public factory. It accesses no database and invokes no model. Formal service uses the declared credential identity `{"authorityId":"child-peer","logicalId":"model"}`. Example control files only coordinate the controlled peer; they grant no Child permission.

## First startup of the public Host and original-identity recovery

This entry invokes the `serve-children` branch of `ManagedApplications.run(..., factory)`. `ManagedServiceMain` still manages original Service, HTTP and CF workers. There is no package-local endpoint bridge or second runtime.

See the [INITIALIZE template](host/config/initialize.template.json) and [RESTORE template](host/config/restore.template.json) for complete fields. They use the current `cfa.managed-read-host/v1` configuration with a closed `children` declaration for allowances and targets. The example parent Session declares only `CHILD_SESSIONS`, not updates, pause or foreground Publication. Replace database/private-file paths and both actual Release references in the templates. `defaultReleaseRef` must be the `prepare-children` parent, and the target `releaseRef` must come from ordinary `prepare`.

- Optional `sessionControls` declares parent Session update/pause allowances only; `sessionForks` also applies to parent only. A Child target independently declares `SESSION_UPDATES` (allowance `1`) and `TURN_PUBLICATION`: a new link configures once in the original CREATE/UPDATE/SUBMIT transaction; follow-up always reuses that configuration without another update. The target does not inherit parent control allowances or Fork. Its permissions, RunLimits, original qualification and configuration revision/digest continue to be validated by the existing owner.
- `children.targets[].actor` follows the original Host's `{issuer,subject,kind}` and must exactly match `auth.business`. Trusted configuration provides target owner and current permissions; target registration material grants no additional permission.
- The four `runLimits` fields are decimal strings frozen through original UPDATE_SESSION. Other RunLimits follow existing defaults; the example does not claim arbitrary budget fields are configurable.
- On first startup `children.state.mode` is `INITIALIZE`, and `path` must not exist. Assembly saves actual target descriptors before starting workers. On restart change to `RESTORE`, using the same original file, database, Releases, encryption keys, owner and fixed JARs.
- Inbox/material secret files store **canonical Base64 text of 32-byte keys**, with mode `0600`, not the old fixture's raw32 files. Database passwords, business tokens and model tokens also use original file/env secret forms.

Database creation and lifecycle belong to the deployer. Install original migrations with separate `cfa.managed-read-install/v1` configuration (only `schema` and `source`); service startup does not replace installation:

```sh
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control admin-install /absolute/install.json
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor /absolute/control serve-children /absolute/host-initialize.json
```

After successful first startup the state file uses `cfa.managed-child-target-state/1`, with exactly `schema` and `targets`; each target contains `targetId`, `bindingRef` and original `descriptor`. This is the sole discovery and recovery material. Do not invent bindingRef, substitute descriptor or refresh target scope by deleting the original file. Restart calls the same main with `host-restore.json` and does not rewrite original state bytes.

## Public consumer

Client reads actual target references from Host-saved `children.state.path`, selecting the exact member by `targetId`. State is neither authorization nor a separate command ledger. There is no extra `target.json` marker in this directory.

Client configuration:

```json
{"schema":"example.managed-child-http/1","sessionBaseUri":"http://127.0.0.1:PORT","credentialFile":"/absolute/private/business-token","issuerId":"child-consumer","subjectId":"child-owner","commandPrefix":"original-child","controlDirectory":"/absolute/control","targetStateFile":"/absolute/child-target-state.json","targetId":"controlled-child"}
```

```sh
java -cp "$LONGO_CHILD_CLIENT_CP" example.managedchild.ManagedChildClient exercise /absolute/client.json /absolute/new/consumer-evidence
```

A successful scenario has 5 Provider calls, 3 original Runs, 1 target Session and 2 goals. Client checks original-key replay, goal revision on the same link, original CREATE/UPDATE/SUBMIT, complete delivery material, both original collect calls and explicit `RunTranscript` adoption positions. Retain returned original commands, target descriptor, Releases, configuration, credentials and database.

After stopping and restarting the same Host, update only the service base URI in the Client configuration. A second JVM verifies original facts using READ and command lookup. It creates no Session, submits no new key and makes no additional Provider request:

```sh
java -cp "$LONGO_CHILD_CLIENT_CP" example.managedchild.ManagedChildClient verify /absolute/client-restart.json /absolute/new/consumer-evidence /absolute/new/recovery-result.json
```

At peer exit, `peer-evidence/result.json` should record all 5 phases passing. Consumer results are protocol-level observations; database transaction counts, protected-material proof and stop/recovery qualification require independent oracles. On UNKNOWN or failure retain original facts. Do not change key/Run or renew budgets to turn an old failure into success.

## Run the public example with one command

After building both independent POMs and retaining complete JAR classpaths, let the script create its own evidence directory, private example credentials, controlled peer and Host/Client JVMs. It only connects to a caller-provided database and installs original migrations; it does not create, start or stop PostgreSQL. Use a dedicated database and nonexistent output directory for this run.

```json
{"schema":"example.managed-child-run/1","java":"/absolute/jdk25/bin/java","hostClasspathFile":"/absolute/host-classpath.txt","clientClasspathFile":"/absolute/client-classpath.txt","jdbcUrl":"jdbc:postgresql://127.0.0.1:PORT/OWNED_DATABASE","jdbcUser":"SOURCE_USER","jdbcPasswordFile":"/absolute/private/database-password"}
```

```sh
python3 host/tools/run_example.py /absolute/run-config.json /absolute/new/child-example
```

The script generates both Host configurations from actual `prepare` output, completes the original chain with INITIALIZE, starts a second JVM with RESTORE, reads original identities and stops its own processes. Original requests, responses, commands, JAR hashes, target state, restart results and failure logs remain in the new directory. It neither retries failed business operations automatically nor changes keys.

To consume the result, confirm all of the following: script exit code `0`; parseable `result.json` in the same new evidence directory with `passed` strictly `true`; parseable `execution-report.xml` with one testcase for the complete trajectory, zero JUnit failures/errors and no skips. Missing or unreadable files or any failed condition preclude reporting a pass. Neither `result.json`, JUnit nor terminal text alone establishes success. Report-write failure fails the run; the two files are not an atomic publication transaction.

Bounded cleanup under repeated interruption covers registered long-lived direct children `peer`, `host` and `host-restart`. Each uses its original 35-second graceful-stop deadline and subsequent 10-second forced-exit deadline; interruption does not renew them. Synchronous prepare/install/exercise/verify commands remain managed by `subprocess.run`. This cleanup evidence does not establish that every JVM or unknown descendant was reaped.

Passing results apply to artifacts, database and HTTP service configuration used in this run.
