# Managed Branch: public fork consumer of actual Child history

English | [简体中文](README.zh.md)

This standalone POM depends only on Client/Jackson and accesses existing Managed Service through public AgentClient. Host, application author and initial Child scenario continue using `../../managed-child-standalone`. This directory adds BranchClient, a controlled peer supporting seven actual requests and a current Host configuration template explicitly declaring Fork.

## Build and pin artifacts

First install CF/Longo artifacts from the same change into designated Maven repository, then build separately in this directory and original Child Client and Child Host directories:

```sh
mvn -Dmaven.repo.local="$LONGO_BRANCH_M2" package dependency:copy-dependencies
mvn -f ../../managed-child-standalone/pom.xml -Dmaven.repo.local="$LONGO_BRANCH_M2" package dependency:copy-dependencies
mvn -f ../../managed-child-standalone/host/pom.xml -Dmaven.repo.local="$LONGO_BRANCH_M2" package dependency:copy-dependencies
```

Save `$LONGO_BRANCH_CP`, `$LONGO_CHILD_CLIENT_CP` and `$LONGO_CHILD_HOST_CP` respectively: corresponding application JAR first, then ordered dependency JARs resolved by its standalone POM. Do not duplicate dependencies or use workspace classes. Release preparation, first start and RESTORE must use identical Host JAR bytes.

Following the [original Child example](../../managed-child-standalone/README.md), prepare control directory, private credentials, model definitions, parent/target Release and source database. This scenario uses its own peer instead of original five-request peer:

```sh
python3 tools/child_model_peer.py /absolute/peer.json
```

peer.json fields match original Child example: schema `example.child-model-peer/1`, port, credentialFile, evidenceDirectory and controlDirectory. Read ready.json for actual endpoint used by parent/target model definitions. Peer verifies original five Child requests, then source-suffix and branch requests. It checks branch uses both original Child deliveries without subsequently appended source content.

## Explicit Fork configuration

Use `config/initialize.template.json` to fill original database, credentials, Release digest, bundle and target state path. Template has no actual credentials. Replace every path and digest placeholder with actual values for this run. Execution entry remains `serve-children`:

```sh
java -cp "$LONGO_CHILD_HOST_CP" example.managedchild.ManagedChildAuthor \
  /absolute/control serve-children /absolute/host-initialize.json
```

Current `cfa.managed-read-host/v1` explicitly declares Fork through `sessionForks`. Fork does not require `sessionControls`; this example also declares `children` and uses `serve-children`. Optional controls apply only to parent Session. Initial target configuration allowance is independently declared by Child protocol. All four Fork fields are canonical positive integer strings:

```json
"sessionForks": {
  "maxDepth": "3",
  "maxSourceFacts": "4096",
  "maxSourceMessages": "4096",
  "maxSourceBytes": "4194304"
}
```

Maximums respectively 16, 65536, 65536, 67108864. No implicit defaults or numeric coercion. Current business actor needs explicit FORK_SESSION, CREATE_SESSION and READ permissions plus existing original Child scenario permissions. Configured capability does not grant permission.

Host chooses READ, Memory or Child through public entry point, then adds Fork according to explicit declaration. Parent Session here has `CHILD_SESSIONS`, `SESSION_FORKS` and template-declared `SESSION_UPDATES`, `TURN_PAUSE`; Child target has only `SESSION_UPDATES` (initial allowance 1) and `TURN_PUBLICATION`, inheriting neither parent control allowance nor Fork. Ordinary READ/Memory configuration may omit `children` and enable Fork independently via `serve`/`serve-memory`.

## Consumption and recovery

client.json follows original Child example with sessionBaseUri, credentialFile, issuerId, subjectId, commandPrefix, controlDirectory, targetStateFile and targetId. BranchClient uses first four; actor kind fixed SERVICE. After port changes update only sessionBaseUri, preserving identity, original key, state file and Release bytes.

Run original Child consumer first to produce original.json containing original parent Session, Run and Child command identities. Then run Branch:

```sh
java -cp "$LONGO_CHILD_CLIENT_CP" example.managedchild.ManagedChildClient \
  exercise /absolute/client.json /absolute/new/child-evidence
java -cp "$LONGO_BRANCH_CP" example.managedchild.BranchClient \
  exercise /absolute/client.json /absolute/new/child-evidence /absolute/new/branch-evidence
```

Branch exercise starts eight same-key requests and requires the same receipt/target; verifies PG target initial head is actual genesis 1; forks again; appends source suffix; confirms original-key replay does not change source; target submits new Turn and completes independent Run. Original controlled peer checks full effective input and prevents source suffix leakage.

Stop Host orderly, change original children.state.mode to RESTORE, and retain same state.path, complete domain, secret, Release and Host JAR; start through original entry point. Update actual new port in client.json, then run:

```sh
java -cp "$LONGO_BRANCH_CP" example.managedchild.BranchClient \
  verify /absolute/client-after-restart.json /absolute/new/child-evidence \
  /absolute/new/branch-evidence /absolute/new/restart-result.json
```

verify requires original Fork receipt bytes, original parent scope/key lookup, target Run, SUBMIT receipt and original Child adoption Run identities all preserved, with no substitute target. On success stop Host and peer orderly and inspect both result.json outputs. All output directories/result files must be new paths; failures exit nonzero and retain original evidence.

## Verification scope

This package grants no production, full Branch/Child, workspace isolation, strong writes or GC deletion qualification. Controlled peer is not live model-quality evaluation. This directory does not create or control database lifecycle.
