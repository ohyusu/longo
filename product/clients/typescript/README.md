# Longo App Protocol TypeScript client

English | [简体中文](README.zh.md)

This is the TypeScript client for the Longo App Protocol. It has no JavaScript runtime dependencies and is currently used from the source repository, not published to npm.

The Java process validates operations and manages execution. The client handles:

- strict, bounded JSONL framing and response correlation;
- protocol-version negotiation and bounded concurrent multi-task lifecycle;
- contiguous event-sequence and unique-event checks;
- lossless final/structured chunk reconstruction and SHA-256 validation;
- approval/control requests and bounded artifact/diff reads;
- exact validation for bounded Session list/fork/transcript/lineage results, including immutable
  model profiles, parent closure and the closed `COMPLETED/INCOMPLETE` committed-tail enum;
- exact-argv, no-shell child-process supervision.

It does not implement an Agent loop, Session store, Effect policy, approval runtime semantics, verification policy, durable recovery, sandbox, or remote service. Use the [App Server protocol reference](https://github.com/ohyusu/longo/blob/main/docs/reference/APP_SERVER_PROTOCOL.md) for exact method and capability contracts.

## Verify

The pinned toolchain is Bun 1.3.14 and TypeScript 7.0.2. From the repository
root:

```bash
sh scripts/verify-typescript-client.sh
```

The script performs a frozen, lifecycle-script-free install from the public
npm registry, strict type checking, protocol/client tests, and an ESM Node
build. Generated protocol declarations live in
`product/clients/protocol/generated/app-protocol.ts`; never edit them by hand.

## Installed package verification

Build a local package and test it from a fresh directory:

```sh
python3 scripts/verify-typescript-package.py
```

This check is also the final stage of `verify-typescript-client.sh`. It checks all
nine package-name exports under Node and Bun, shared constructor/error identity,
strict external NodeNext declarations, and a browser build of the `./client`
entry. Use `--output PATH` to retain verification evidence outside the checkout. It does not start
a Java service, publish a package, or grant Managed/production qualification.

`npm pack --ignore-scripts` requires a completed `bun run build`. Only `dist`, the two language editions of the README
and normal package metadata are shipped. The generated protocol declarations
are included under `dist/types`; no package export reaches checkout sources.
Bun ESM splitting preserves shared class identity across the root and subpaths.

The root entry owns Node process supervision. Browser consumers use
`@ohyusu/longo-app-client/client`; its reachable shared chunks contain no
Node runtime imports. `@types/node` is an explicit production **type** dependency
because the existing `TransportExit.signal` contract uses `NodeJS.Signals`.
A preserved declaration reference loads that dependency even when a consumer
sets `types: []`. There is no added JavaScript runtime dependency and no copied
or widened signal union.

Web, Desktop and Terminal consume the same package exports. From a product client
directory, run `bun run prepare:client` to install the locked dependencies and
materialize a private App Client snapshot. Checks, tests and builds invoke this
preparation automatically through their `bun run` pre-hooks. The snapshot is
built from the exact SDK and generated protocol sources in a separate directory;
identical inputs reuse the build. Product clients do not read the SDK's shared
`dist` or one another's installed package. Do not run concurrent installations
or builds of the same product client while editing its inputs.

## Host integration

The application supplies the exact Java command and all application-owned
model/workspace configuration. No shell is involved:

```ts
import {
  LongoAppClient,
  plainPromptSubmission,
  spawnAppServer,
} from "@ohyusu/longo-app-client";

const transport = spawnAppServer({
  command: javaExecutable,
  args: appServerArguments,
  cwd: workspace,
  env: approvedEnvironment,
});
const client = new LongoAppClient(transport, {
  clientVersion: "my-longo-host/0.1.0",
});

try {
  await client.initialize();
  const run = await client.startRun({
    prompt: plainPromptSubmission("Reply with a one-sentence greeting."),
    inputId: crypto.randomUUID(),
    sessionId: "",
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: {},
  });
  if (run.outcome === "STARTED") {
    const terminal = await client.waitForTerminal(run.runId);
    console.log(terminal.finalText);
  }
  await client.shutdown();
} finally {
  await client.close();
}
```

A new task gets a fresh `inputId`. To retry the same submission, retain its
original identity and parameters. An `ALREADY_COMMITTED` response refers to
the original Run and produces no new terminal event. Before sending a request, retain the exact input identity and parameters. `AppRequestNotSent` means the client rejected a queued request before its first write; a transport failure after handing it to the transport cannot prove non-admission. Resolve the original task or receipt rather than minting a new input ID. Hosts that advertise
`parallelRuns` can run independent Sessions concurrently up to `maxActiveRuns`.

Use `NORMAL` for an ordinary task. To resume an interrupted task, call
`recoverSession(...)` and start the returned target with `RECOVERY`.
`DELIVERY_RECOVERY` is available when the Host advertises `deliveryRecovery`
and the completed Session has outstanding workspace verification.

Approval requests are observed through `onEvent`; the integrating client must render the exact
request and call `respondApproval`. Accepting an event is not permission to
invent or widen an operation. A client protocol violation closes the owned
process and rejects every pending request/run waiter.

## Alpha limitations

The App Server admits one to eight active Runs, as explicitly declared by the
Host, and 256 total Runs per process. The bundled local-workspace Host currently
admits one Run so two agents cannot race on the same checkout; an isolated
multi-workspace Host may advertise up to eight. Every Run receives fresh Host
resources and terminal artifact/diff evidence is retained within a fixed
process bound. Renderer startup uses `initializeOrAttach()`: it first reads the
Host's frozen negotiation through `runtime/attach`, then rebuilds current Run
membership through `runtime/list` and exact per-Run snapshots. A fresh Host's
explicit `NOT_INITIALIZED` response permits one initialize request; a competing
accepted initialize is recovered through one final read-only attach.

This path works without retained browser initialization metadata and requires a
Host that provides `runtime/attach`. The first-party Host and SDK/Web are updated
together; an older Host's `METHOD_NOT_FOUND` ends this handshake. The existing
`initialize()` and `resumeInitialization()` APIs remain available to their callers.
A caller using `resumeInitialization()` must bind the validated retained negotiation
to the transport's exact process epoch, then call `reattachRuntime()` to read
current Run facts. There is no remote auth,
multi-tenant daemon, or public compatibility promise. Publication still
requires the cross-language golden corpus, transport/race/soak evidence,
security review and the two first-party consumers described in the
[App Server protocol reference](https://github.com/ohyusu/longo/blob/main/docs/reference/APP_SERVER_PROTOCOL.md).
