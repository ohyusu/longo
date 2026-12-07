# Managed Context standalone consumer

English | [简体中文](README.zh.md)

The client consumes Managed Retrieval through public Client and Session contracts, with no repository parent or CF worker dependency. The standalone Host and acceptance driver use same-version protocol implementation to generate and verify materials. Internal encoders are not application extension APIs. This example verifies only the declared Retrieval scenario.

The client verifies one complete trajectory:

1. Create a PG Session with explicit retrieval policy and submit a foreground Turn.
2. While the actual model request is gated, submit the same preparation command concurrently eight times and verify equal original receipts.
3. After source read begins, release foreground execution; observe `publication=SEALED`, foreground success and overall state still `RUNNING`.
4. The original source remains `RUNNING` when the successor Turn completes; record successor history position.
5. Release the original source, observe original work success and old Run settlement, and verify neither old publication nor successor history is rewritten.
6. A new Turn uses the exact candidate through `SubmitRequest.withContext`; verify actual answer, adoption record and context revision.
7. After normal Host stop and confirmed resource release, restart with the same database, keys, release bundle and dependencies. A second Client JVM queries the original five commands, adoption record and output materials, comparing receipt bytes, original digest/length/content and unchanged entry counts.

Expected entry counts: Provider 3, source 1, rank 1, Tool 0; three native Runs complete. Separate conformance tests verify receipt recovery, source revocation, CAS, rollback and forced-termination windows.

## Build and run

After installing the paired public artifacts, run from an independent directory:

```sh
mvn -B package dependency:copy-dependencies -DoutputDirectory=target/runtime
java -cp 'target/managed-context-consumer-1.0.0.jar:target/runtime/*' \
  example.managedcontext.ManagedContextClient exercise client.json new-evidence
java -cp 'target/managed-context-consumer-1.0.0.jar:target/runtime/*' \
  example.managedcontext.ManagedContextClient verify client.json new-evidence recovery.json
```

`client.json` strictly contains the following fields. Credentials are kept in the referenced local file and not logged in output:

```json
{
  "schema": "example.managed-context-http/1",
  "sessionBaseUri": "http://127.0.0.1:8080",
  "credentialFile": "/absolute/path/business-token",
  "issuerId": "context-consumer",
  "subjectId": "context-owner",
  "policyId": "lookup",
  "commandPrefix": "managed-context-original",
  "controlDirectory": "/absolute/path/owned-controls"
}
```

Use the actual Host `READY` URI directly; the Client appends the `/v1` route. Preserve the original command scope/key during retry and recovery. On failure, retain `new-evidence`, original database and gate records rather than fabricating successful recovery with a different key.

## Controlled Host verification contract

This is a local gating protocol for the application example, not a product HTTP API. The Host must use an actual registered new Context graph, original CF workers and PG authority, and record these facts at actual entry points:

| Gate/fact | Host behavior |
|---|---|
| User input `MANAGED_CONTEXT origin` | Actual provider entry creates `origin-entered`, waits for `origin-release`, then answers normally |
| Policy `lookup` source | Actual reader entry creates `source-entered`, waits for `source-release`, then returns authorized document `RETRIEVED_FACT: retention=30 days` |
| User input `MANAGED_CONTEXT successor` | Completes normally without waiting for old source |
| User input `MANAGED_CONTEXT adopt` | Checks retrieved content and complete history suffix in actual model request; answers `RETRIEVED:30 days` only when evidence exists |
| `probe.json` | Atomically replaces JSON; `providerEntries`, `toolEntries`, `sourceReads`, `rankerEntries` increment from actual entries; bytes stay unchanged during stable observation |

The client creates only the two release files. It does not generate entered records on behalf of Host or alter counters. All gates must reside in this run's exclusive directory and not overwrite other runs. Default observation boundary is 40 seconds each. On failure retain the last original observation without automatically expanding timeout.

The paired `host/` has a separate POM and service JVM, explicitly uses `ManagedApplications.prepareContext` and actual source binding. Client dependencies exclude service, PG and CF. The controlled model peer receives input through actual HTTP. Results verify transport and execution contracts only, not live model quality.
