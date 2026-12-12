# Managed explicit Memory public consumer

English | [简体中文](README.zh.md)

This standalone application uses public `ManagedApplications`, the original Managed Service, HTTP Client and PostgreSQL transaction domain. Host generates the original Agent graph with ordinary `prepare` and explicitly composes the `MEMORY` capability through `serve-memory`. No new Memory service, configuration format, automatic extraction, vector retrieval or independent scheduler is added.

The Provider is an inspectable controlled HTTP peer, verifying only actual inputs, source propagation and revocation boundaries. It does not establish model quality, full Memory qualification or competitive advantage.

This example verifies two Sessions under the same owner, history inheritance, original source revocation, and restart recovery under the original database, Release, keys and identity. Recovery must not add model calls.

## Run against pinned installed artifacts

Install CF/Longo dependencies of the same candidate into the Maven repository designated by LONGO_MEMORY_M2, then run separately in this directory and host/:

```sh
mvn -Dmaven.repo.local="$LONGO_MEMORY_M2" package dependency:copy-dependencies
```

Use the saved fixed ordered JAR classpaths (including application JARs) for prepare, inspect and serve. Do not change classpath contents after prepare. `$LONGO_MEMORY_HOST_CP` and `$LONGO_MEMORY_CLIENT_CP` are the exact classpaths of the two standalone applications respectively. Client POM includes only Client and Jackson, without database or Host privileges.

Create a private credential file and new evidence directory configuration for the peer first. After startup read the original endpoint from `ready.json`:

```json
{"schema":"example.memory-model-peer/1","port":0,"credentialFile":"/absolute/private/peer-token","evidenceDirectory":"/absolute/new/peer-evidence"}
```

```sh
python3 host/tools/memory_model_peer.py /absolute/peer-config.json
```

Application definition contains application data only:

```json
{"schema":"example.managed-memory-definition/1","endpoint":"http://127.0.0.1:PORT/generate"}
```

```sh
java -cp "$LONGO_MEMORY_HOST_CP" example.managedmemory.ManagedMemoryHost /absolute/control prepare /absolute/definition.json /absolute/new/bundle
java -cp "$LONGO_MEMORY_HOST_CP" example.managedmemory.ManagedMemoryHost /absolute/control serve-memory /absolute/host.json
```

Host uses the current strict `cfa.managed-read-host/v1` configuration; see the [general author guide](../managed-application-standalone/README.md) for all fields. Reuse original source, inbox/material keys, Release bundle and owner. The sole logical identity of this application's model credential is `{"authorityId":"memory-peer","logicalId":"model"}`; its `secret` uses existing file/env secret representation. The business actor must be granted at least independent `CREATE_SESSION`, `SUBMIT`, `READ`, `CONTRIBUTE_MEMORY`, `REVOKE_MEMORY_SOURCE` and `USE_MEMORY`; contribution and revocation are not inferred from READ/USE. Permission configuration takes effect in the new Host process as usual.

Client configuration:

```json
{"schema":"example.managed-memory-http/1","sessionBaseUri":"http://127.0.0.1:PORT","credentialFile":"/absolute/private/business-token","issuerId":"memory-consumer","subjectId":"memory-owner","commandPrefix":"memory-original-01","controlDirectory":"/absolute/control"}
```

`sessionBaseUri` points to the service base URI as in the original HTTP Client. `controlDirectory` must match Host's first argument; Host writes actual requests/responses under its `provider-entries` without changing requests or authorization.

```sh
java -cp "$LONGO_MEMORY_CLIENT_CP" example.managedmemory.ManagedMemoryClient exercise /absolute/client.json /absolute/new/consumer-evidence
```

The actual trajectory requires four Provider calls: original P; exact claim A; history-only B without explicit Memory; and clean after revocation. Peer checks that A actually enters Provider, B actually inherits A, and clean excludes revoked derived content while retaining the same original USER message. Through two Sessions under the same owner, Client contributes, uses, derives `Output(B)` and revokes original P, verifying A and derived claims are unavailable, late contribution is definitively rejected and original key not admitted. Replaying successful commands preserves original receipts.

After stopping and restarting Host, keep the same database, Release, keys, actor/owner and commandPrefix; update only the service base URI in the Client configuration. Second JVM reads only original commands and materials:

```sh
java -cp "$LONGO_MEMORY_CLIENT_CP" example.managedmemory.ManagedMemoryClient verify /absolute/client.json /absolute/new/consumer-evidence /absolute/new/recovery-result.json
```

Verification must make zero new Provider calls. After stopping the original peer, its `result.json` should record all four stages passing. Retain original JSON, requests/responses, commands, JAR hashes, process identities and original failures from every stage. Do not repair failures by recreating Session or sending a new key. Creation and shutdown of PG, Host and Provider belong only to this formal verification owner; source code does not start or stop existing databases.
