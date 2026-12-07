import { expect, test } from "bun:test";
import {
  AppProtocolViolation,
  AppRequestNotSent,
  AppTransportClosed,
  LongoAppClient,
  DEFAULT_CLIENT_CAPABILITIES,
  plainPromptSubmission,
  type AppByteTransport,
  type InitializeResult,
  type TransportExit,
} from "../src/index.js";

for (const endOutput of [false, true]) {
  test(`a failed close settles connection and pending observers once (EOF first: ${endOutput})`, async () => {
    const fixture = new LifecycleTransport(false);
    const closing = deferred<void>();
    const releaseClose = deferred<void>();
    const received = deferred<void>();
    const eof = deferred<void>();
    const failure = new Error("Transport could not finish closing");
    let closes = 0;
    const client = new LongoAppClient({
      readable: { async *[Symbol.asyncIterator]() {
        yield* fixture.readable;
        eof.resolve();
      } },
      async write() { received.resolve(); },
      async close() {
        closes++;
        closing.resolve();
        await releaseClose.promise;
        throw failure;
      },
    }, { clientVersion: "close-failure-test" });
    const pending = client.initialize().catch(cause => cause);
    await bounded(received.promise);
    const terminal = client.waitForTerminal("run-fixture").catch(cause => cause);
    const completion = client.waitUntilClosed().catch(cause => cause);
    const first = client.close().catch(cause => cause);
    const second = client.close().catch(cause => cause);
    try {
      await bounded(closing.promise);
      if (endOutput) {
        await fixture.close();
        await bounded(eof.promise);
      }
      releaseClose.resolve();
      expect(await bounded(first)).toBe(failure);
      expect(await bounded(second)).toBe(failure);
      expect(await bounded(client.close().catch(cause => cause))).toBe(failure);
      expect(closes).toBe(1);
      for (const observer of [completion, pending, terminal]) expect(await bounded(observer)).toBe(failure);
    } finally {
      releaseClose.resolve();
      await fixture.close();
    }
  });
}

for (const ending of ["close", "write failure"] as const) {
  test(`a queued Run cancellation is rejected without writing after ${ending}`, async () => {
    const fixture = new LifecycleTransport(true);
    const entered = deferred<void>();
    const releaseWrite = deferred<void>();
    const closing = deferred<void>();
    const releaseClose = deferred<void>();
    const writes: string[] = [];
    const client = new LongoAppClient({
      readable: fixture.readable,
      async write(bytes) {
        const {method} = JSON.parse(new TextDecoder().decode(bytes)) as { method: string };
        writes.push(method);
        if (method === "initialize") return fixture.write(bytes);
        if (method === "session/authority") {
          entered.resolve();
          await releaseWrite.promise;
          if (ending === "write failure") throw new Error("Connection lost during write");
        }
      },
      async close() {
        closing.resolve();
        await releaseClose.promise;
        return fixture.close();
      },
    }, { clientVersion: "queued-close-test" });
    await bounded(client.initialize());
    const inFlight = client.request("session/authority", {}).catch(cause => cause);
    await bounded(entered.promise);
    const queued = client.cancelRun({ runId: "run-fixture", reason: "test" }).catch(cause => cause);
    const close = ending === "close" ? client.close() : undefined;
    try {
      if (ending === "write failure") releaseWrite.resolve();
      await bounded(closing.promise);
      expect(await bounded(queued)).toBeInstanceOf(AppRequestNotSent);
      releaseWrite.resolve();
      releaseClose.resolve();
      expect(await bounded(inFlight)).not.toBeInstanceOf(AppRequestNotSent);
      await bounded(close ?? client.close());
      expect(writes).toEqual(["initialize", "session/authority"]);
    } finally {
      releaseWrite.resolve();
      releaseClose.resolve();
      await client.close();
    }
  });
}

test("close before the first write preserves a normal transport exit", async () => {
  const fixture = new LifecycleTransport(true);
  const client = new LongoAppClient(fixture, { clientVersion: "close-before-write" });
  const initialization = client.initialize().catch(cause => cause);
  const closing = client.close();
  expect(await bounded(initialization)).toBeInstanceOf(AppRequestNotSent);
  const exit = await bounded(closing);
  await bounded(client.waitUntilClosed());
  expect(await bounded(client.close())).toBe(exit);
  expect(fixture.writes).toBe(0);
  expect(fixture.closeCalls).toBe(1);
});

test("acknowledged shutdown and concurrent closes share the original transport exit", async () => {
  const fixture = new LifecycleTransport(true, undefined, { responses: { "runtime/shutdown": { accepted: true } } });
  const entered = deferred<void>();
  const release = deferred<void>();
  const client = new LongoAppClient({
    readable: fixture.readable,
    write: bytes => fixture.write(bytes),
    async close() {
      entered.resolve();
      await release.promise;
      return fixture.close();
    },
  }, { clientVersion: "shutdown-close-test" });
  await bounded(client.initialize());
  const shutdown = client.shutdown();
  try {
    await bounded(entered.promise);
    const closing = client.close();
    release.resolve();
    expect((await bounded(shutdown)).exit).toBe(await bounded(closing));
    await bounded(client.waitUntilClosed());
    expect(fixture.closeCalls).toBe(1);
  } finally {
    release.resolve();
    await client.close();
  }
});

test("close settles initialization between its response and initialized event", async () => {
  const transport = new LifecycleTransport(false);
  const client = new LongoAppClient(transport, { clientVersion: "lifecycle-test" });
  const initializing = client.initialize();
  const outcome = initializing.then(
    () => ({ kind: "success" as const }),
    (failure: unknown) => ({ kind: "failure" as const, failure }),
  );
  try {
    await bounded(transport.responseConsumed.promise);
    await bounded(client.close());
    await bounded(client.waitUntilClosed());
    const settled = await bounded(outcome);
    expect(settled.kind).toBe("failure");
    if (settled.kind === "failure") expect(settled.failure).toBeInstanceOf(AppTransportClosed);
    expect(transport.writes).toBe(1);
    expect(transport.closeCalls).toBe(1);
  } finally {
    if (!transport.closed) await bounded(client.close());
  }
});

test("close before initialize stays handled and sends no request", async () => {
  const transport = new LifecycleTransport(false);
  const client = new LongoAppClient(transport, { clientVersion: "lifecycle-test" });
  try {
    await bounded(client.close());
    await bounded(client.waitUntilClosed());
    await expect(bounded(client.initialize())).rejects.toMatchObject({
      reasonCode: "client.invalid-state",
    });
    // Bun reports any unhandled rejection; drain the deferred rejection microtasks.
    await Promise.resolve();
    await Promise.resolve();
    expect(transport.writes).toBe(0);
    expect(transport.closeCalls).toBe(1);
  } finally {
    if (!transport.closed) await bounded(client.close());
  }
});

test("close during retained Run attachment never reopens request admission", async () => {
  const runId = "run-closing-attachment";
  const snapshot = {
    lifecycle: "RUNNING", sessionId: "session-closing-attachment", runId,
    snapshotSequence: 1, cursor: 0, nextCursor: -1, totalEvents: 1, complete: true,
    events: [{
      schemaVersion: 1, eventId: "event_closing_attachment_1",
      sessionId: "session-closing-attachment", runId, turnId: "", toolCallId: "",
      sequence: 1, occurredAt: "2026-10-28T00:00:00Z",
      type: "run/started", authoritative: false, data: { state: "RUNNING" },
    }],
  };
  const fixture = new LifecycleTransport(true, undefined, {
    initializeResult: { ...initializationResult(), retainedRunIds: [runId] },
    responses: { "runtime/snapshot": snapshot },
  });
  const snapshotBuffered = deferred<void>();
  const releaseSnapshot = deferred<void>();
  const closeEntered = deferred<void>();
  const releaseClose = deferred<void>();
  let snapshotRequestId: string | undefined;
  let closePromise: Promise<TransportExit> | undefined;
  const transport: AppByteTransport = {
    readable: {
      async *[Symbol.asyncIterator]() {
        for await (const bytes of fixture.readable) {
          const response = JSON.parse(new TextDecoder().decode(bytes)) as { readonly id?: string };
          if (snapshotRequestId !== undefined && response.id === snapshotRequestId) {
            // The original request was written and its valid response is buffered.
            // Closing may drain that response, but must not restore request admission.
            snapshotBuffered.resolve();
            await releaseSnapshot.promise;
          }
          yield bytes;
        }
      },
    },
    async write(bytes) {
      if (closePromise !== undefined) throw new AppTransportClosed("Fixture transport is closing");
      const request = JSON.parse(new TextDecoder().decode(bytes)) as { readonly id: string; readonly method: string };
      if (request.method === "runtime/snapshot") snapshotRequestId = request.id;
      await fixture.write(bytes);
    },
    close() {
      closePromise ??= (async () => {
        closeEntered.resolve();
        await releaseClose.promise;
        return fixture.close();
      })();
      return closePromise;
    },
  };
  const client = new LongoAppClient(transport, { clientVersion: "closing-attachment-test" });
  const initialization = client.initialize().then(
    () => ({ kind: "resolved" as const }),
    (failure: unknown) => ({ kind: "rejected" as const, failure }),
  );
  let closing: Promise<TransportExit> | undefined;
  try {
    await bounded(snapshotBuffered.promise);
    closing = client.close();
    await bounded(closeEntered.promise);
    expect(fixture.closed).toBe(false);
    releaseSnapshot.resolve();
    const outcome = await bounded(initialization);
    let readAdmission: "blocked" | "admitted" = "blocked";
    let readFailure: unknown;
    try {
      const read = client.request("session/authority", {});
      readAdmission = "admitted";
      void read.catch(() => undefined);
    } catch (failure) {
      readFailure = failure;
    }
    expect({
      initialization: outcome.kind,
      readAdmission,
      transportCloseCompleted: fixture.closed,
      originalWrites: fixture.writes,
    }).toEqual({
      initialization: "rejected",
      readAdmission: "blocked",
      transportCloseCompleted: false,
      originalWrites: 2,
    });
    if (outcome.kind === "rejected") expect(outcome.failure).toBeInstanceOf(AppTransportClosed);
    expect(readFailure).toMatchObject({ reasonCode: "client.invalid-state" });
  } finally {
    releaseSnapshot.resolve();
    releaseClose.resolve();
    await bounded(closing ?? client.close());
  }
  expect(fixture.closeCalls).toBe(1);
  await bounded(client.waitUntilClosed());
});

test("close preserves an already successful initialization", async () => {
  const transport = new LifecycleTransport(true);
  const client = new LongoAppClient(transport, { clientVersion: "lifecycle-test" });
  const initializing = client.initialize();
  try {
    const initialized = await bounded(initializing);
    expect(initialized.event.type).toBe("initialized");
    expect(initialized.snapshots).toEqual([]);
    await bounded(client.close());
    await bounded(client.waitUntilClosed());
    expect(await bounded(initializing)).toBe(initialized);
    expect(transport.writes).toBe(1);
    expect(transport.closeCalls).toBe(1);
  } finally {
    if (!transport.closed) await bounded(client.close());
  }
});

test("throwing diagnostics preserve capability rejection and close the transport", async () => {
  const transport = new LifecycleTransport(false);
  const diagnosticCanary = new Error("diagnostic-canary");
  let diagnostics = 0;
  const client = new LongoAppClient(transport, {
    clientVersion: "lifecycle-test",
    capabilities: { ...DEFAULT_CLIENT_CAPABILITIES, assistantDeltas: false },
    onDiagnostic: () => {
      diagnostics++;
      throw diagnosticCanary;
    },
  });
  try {
    const failure: unknown = await bounded(client.initialize().then(
      () => undefined,
      (cause: unknown) => cause,
    ));
    expect(failure).toBeInstanceOf(AppProtocolViolation);
    expect(failure).toMatchObject({ reasonCode: "client.capability-escalation" });
    expect(failure).not.toBe(diagnosticCanary);
    expect(transport.closeCalls).toBe(1);
    expect(transport.closed).toBe(true);
    expect(diagnostics).toBe(1);
    await expect(bounded(client.waitUntilClosed())).rejects.toBe(failure);
  } finally {
    if (!transport.closed) await bounded(client.close());
  }
});

for (const method of ["steer", "followUp"] as const) {
  test(`${method} rejects a receipt for another input identity`, async () => {
    const transport = new LifecycleTransport(true, "input-other");
    const client = new LongoAppClient(transport, { clientVersion: "receipt-test" });
    try {
      await startActiveRun(client);
      await expect(bounded(client[method]({
        runId: "run-fixture",
        inputId: "input-original",
        prompt: plainPromptSubmission("Retain this exact control input."),
      }))).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
      expect(transport.writes).toBe(3);
      expect(transport.closeCalls).toBe(1);
    } finally {
      if (!transport.closed) await bounded(client.close());
    }
  });
}

test("steer accepts the same retained input identity with FOLLOW_UP placement", async () => {
  const transport = new LifecycleTransport(true);
  const client = new LongoAppClient(transport, { clientVersion: "receipt-test" });
  try {
    await startActiveRun(client);
    const params = {
      runId: "run-fixture",
      inputId: "input-retained",
      prompt: plainPromptSubmission("Retain this exact control input."),
    };
    const original = await bounded(client.followUp(params));
    const retained = await bounded(client.steer(params));
    expect(retained).toEqual(original);
    expect(retained.inputId).toBe(params.inputId);
    expect(retained.placement).toBe("FOLLOW_UP");
    expect(transport.writes).toBe(4);
  } finally {
    if (!transport.closed) await bounded(client.close());
  }
});

for (const method of ["startRun", "steer", "followUp"] as const) {
  test(`input identity normalization: ${method} accepts the Java-trimmed receipt for U+001F boundaries`, async () => {
    const inputId = "\u001Finput-original\u001F";
    const transport = identityTransport(method, "input-original");
    const client = new LongoAppClient(transport, { clientVersion: "identity-test" });
    try {
      await prepareIdentityCall(client, method);
      const result = await bounded(invokeIdentityCall(client, method, inputId));
      expect(result).toMatchObject({ inputId: "input-original" });
      expect(transport.inputIds.at(-1)).toBe(inputId);
      expect(transport.writes).toBe(method === "startRun" ? 2 : 3);
      expect(transport.closeCalls).toBe(0);
    } finally {
      if (!transport.closed) await bounded(client.close());
    }
  });

  test(`input identity normalization: ${method} rejects a same-length foreign receipt`, async () => {
    const foreignId = "input-foreignx";
    expect(foreignId.length).toBe("input-original".length);
    const transport = identityTransport(method, foreignId);
    const client = new LongoAppClient(transport, { clientVersion: "identity-test" });
    try {
      await prepareIdentityCall(client, method);
      await expect(bounded(invokeIdentityCall(client, method, "\u001Finput-original\u001F")))
        .rejects.toMatchObject({ reasonCode: "client.result-invalid" });
      expect(transport.writes).toBe(method === "startRun" ? 2 : 3);
      expect(transport.closeCalls).toBe(1);
    } finally {
      if (!transport.closed) await bounded(client.close());
    }
  });

  test(`input identity normalization: ${method} retains the ordinary-space no-send rejection`, async () => {
    const transport = identityTransport(method, "input-original");
    const client = new LongoAppClient(transport, { clientVersion: "identity-test" });
    try {
      await prepareIdentityCall(client, method);
      const sentBefore = transport.writes;
      await expect(bounded(invokeIdentityCall(client, method, " input-original ")))
        .rejects.toMatchObject({ reasonCode: "client.params-invalid" });
      expect(transport.writes).toBe(sentBefore);
      expect(transport.closeCalls).toBe(0);
    } finally {
      if (!transport.closed) await bounded(client.close());
    }
  });
}

type IdentityMethod = "startRun" | "steer" | "followUp";

function identityTransport(method: IdentityMethod, receiptInputId: string): LifecycleTransport {
  return new LifecycleTransport(true, receiptInputId, method === "startRun" ? {
    responses: {
      "run/start": { runId: "run-fixture", inputId: receiptInputId, outcome: "STARTED" },
    },
  } : {});
}

async function prepareIdentityCall(client: LongoAppClient, method: IdentityMethod): Promise<void> {
  if (method === "startRun") await bounded(client.initialize());
  else await startActiveRun(client);
}

async function invokeIdentityCall(
  client: LongoAppClient,
  method: IdentityMethod,
  inputId: string,
): Promise<unknown> {
  const prompt = plainPromptSubmission("Retain the exact sent input identity.");
  if (method === "startRun") {
    return client.startRun({
      inputId, prompt, sessionId: "", intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL", metadata: {},
    });
  }
  return client[method]({ runId: "run-fixture", inputId, prompt });
}

const FIXED_PRICING = {
  available: true,
  currency: "USD",
  inputPerMillion: "1",
  cacheReadPerMillion: "0",
  cacheWritePerMillion: "0",
  outputPerMillion: "2",
  catalogRevision: "fixture-catalog",
  source: "https://example.invalid/pricing",
  rateMode: "FIXED",
};

const CAPABILITY_ENUM_CASES: readonly {
  readonly name: string;
  readonly section: "capabilities" | "pricing";
  readonly patch: Readonly<Record<string, unknown>>;
}[] = [
  { name: "context window mode", section: "capabilities", patch: { contextWindowMode: ["SHARED"] } },
  { name: "prompt cache mode", section: "capabilities", patch: { promptCacheMode: ["NONE"] } },
  { name: "input modality", section: "capabilities", patch: { inputModalities: ["TEXT", ["IMAGE"]] } },
  { name: "pricing rate mode", section: "pricing", patch: { ...FIXED_PRICING, rateMode: ["FIXED"] } },
];

for (const entry of CAPABILITY_ENUM_CASES) {
  test(`initialize rejects an array masquerading as ${entry.name}`, async () => {
    const result = initializationWithProfile({
      [entry.section]: {
        ...initializationResult().productHost.modelProfiles[0]![entry.section],
        ...entry.patch,
      },
    });
    const transport = new LifecycleTransport(true, undefined, { initializeResult: result });
    const client = new LongoAppClient(transport, { clientVersion: "enum-test" });
    try {
      await expect(bounded(client.initialize())).rejects.toMatchObject({
        reasonCode: "client.result-invalid",
      });
      expect(transport.writes).toBe(1);
      expect(transport.closeCalls).toBe(1);
    } finally {
      if (!transport.closed) await bounded(client.close());
    }
  });
}

test("initialize retains actual enum strings including image capability and fixed pricing", async () => {
  const result = initializationWithProfile({
    capabilities: {
      ...initializationResult().productHost.modelProfiles[0]!.capabilities,
      inputModalities: ["TEXT", "IMAGE"],
    },
    pricing: FIXED_PRICING,
  });
  const transport = new LifecycleTransport(true, undefined, { initializeResult: result });
  const client = new LongoAppClient(transport, { clientVersion: "enum-test" });
  try {
    const initialized = await bounded(client.initialize());
    const profile = initialized.result.productHost.modelProfiles[0]!;
    expect(profile.capabilities.contextWindowMode).toBe("SHARED");
    expect(profile.capabilities.promptCacheMode).toBe("NONE");
    expect(profile.capabilities.inputModalities).toEqual(["TEXT", "IMAGE"]);
    expect(profile.pricing.rateMode).toBe("FIXED");
    expect(transport.writes).toBe(1);
  } finally {
    if (!transport.closed) await bounded(client.close());
  }
});

const SESSION_RUN = { sessionId: "session-fixture", runId: "run-fixture" };
const OPERATION_ID = "11111111-1111-4111-8111-111111111111";
const UNSETTLED = {
  ...SESSION_RUN,
  operationId: OPERATION_ID,
  receipt: [],
  reasonCode: "fixture.unknown",
  explanation: "The fixture has no confirmed outcome.",
};
const UNAVAILABLE = {
  ...SESSION_RUN,
  receipt: [],
  reasonCode: "fixture.unavailable",
  explanation: "The fixture has no available preview.",
};
const DELIVERY_ENUM_CASES: readonly {
  readonly name: string;
  readonly method: string;
  readonly result: Readonly<Record<string, unknown>>;
  readonly outcome: "UNKNOWN" | "UNAVAILABLE";
  readonly invoke: (client: LongoAppClient) => Promise<unknown>;
}[] = [
  {
    name: "workspace restoration",
    method: "workspace/revert/apply",
    result: UNSETTLED,
    outcome: "UNKNOWN",
    invoke: (client) => client.applyWorkspaceRevert({
      ...SESSION_RUN, operationId: OPERATION_ID, previewDigest: "a".repeat(64),
    }),
  },
  {
    name: "Git Push preview",
    method: "delivery/git/push/preview",
    result: {
      ...UNAVAILABLE, remote: "", remoteLocation: "", branch: "", remoteRef: "",
      localOid: "", remoteOid: "", previewDigest: "",
    },
    outcome: "UNAVAILABLE",
    invoke: (client) => client.previewGitPush(SESSION_RUN),
  },
  {
    name: "Git Push settlement",
    method: "delivery/git/push",
    result: { ...UNSETTLED, currentRemoteOid: "" },
    outcome: "UNKNOWN",
    invoke: (client) => client.pushGitDelivery({
      ...SESSION_RUN, operationId: OPERATION_ID, remote: "origin",
      remoteLocation: "https://example.invalid/repository.git", branch: "main",
      remoteRef: "refs/heads/main", expectedLocalOid: "a".repeat(40),
      expectedRemoteOid: "", previewDigest: "b".repeat(64),
    }),
  },
  {
    name: "pull request preview",
    method: "delivery/git/pull-request/preview",
    result: {
      ...UNAVAILABLE, host: "", repository: "", baseBranch: "", headBranch: "",
      commitOid: "", previousRequestNumber: 0, suggestedTitle: "", suggestedBody: "",
      previewDigest: "",
    },
    outcome: "UNAVAILABLE",
    invoke: (client) => client.previewGitPullRequest(SESSION_RUN),
  },
  {
    name: "pull request settlement",
    method: "delivery/git/pull-request/create",
    result: UNSETTLED,
    outcome: "UNKNOWN",
    invoke: (client) => client.createGitPullRequest({
      ...SESSION_RUN, operationId: OPERATION_ID, host: "example.invalid",
      repository: "owner/repository", baseBranch: "main", headBranch: "review",
      expectedCommitOid: "a".repeat(40), expectedPreviousRequestNumber: 0,
      title: "Fixture review", body: "A bounded fixture body.", draft: true,
      previewDigest: "b".repeat(64),
    }),
  },
];

for (const entry of DELIVERY_ENUM_CASES) {
  test(`${entry.name} rejects an array masquerading as a non-success outcome`, async () => {
    const transport = new LifecycleTransport(true, undefined, {
      responses: { [entry.method]: { ...entry.result, outcome: [entry.outcome] } },
    });
    const client = new LongoAppClient(transport, { clientVersion: "enum-test" });
    try {
      await bounded(client.initialize());
      await expect(bounded(entry.invoke(client))).rejects.toMatchObject({
        reasonCode: "client.result-invalid",
      });
      expect(transport.writes).toBe(2);
      expect(transport.closeCalls).toBe(1);
    } finally {
      if (!transport.closed) await bounded(client.close());
    }
  });
}

test("actual non-success delivery enums retain UNKNOWN and UNAVAILABLE without retry", async () => {
  const transport = new LifecycleTransport(true, undefined, {
    responses: Object.fromEntries(DELIVERY_ENUM_CASES.map((entry) => [
      entry.method, { ...entry.result, outcome: entry.outcome },
    ])),
  });
  const client = new LongoAppClient(transport, { clientVersion: "enum-test" });
  try {
    await bounded(client.initialize());
    for (const entry of DELIVERY_ENUM_CASES) {
      const result = await bounded(entry.invoke(client));
      expect(result).toMatchObject({ outcome: entry.outcome, receipt: [] });
    }
    expect(transport.writes).toBe(1 + DELIVERY_ENUM_CASES.length);
    expect(transport.closeCalls).toBe(0);
  } finally {
    if (!transport.closed) await bounded(client.close());
  }
});

test("initializeOrAttach rebuilds current Run membership before releasing replayed events", async () => {
  const seen: string[] = [];
  const transport = retainedRunAttachmentTransport();
  const client = new LongoAppClient(transport, { clientVersion: "attachment-test" });
  client.onEvent(event => seen.push(event.type));
  try {
    const connected = await bounded(client.initializeOrAttach());
    expect(connected.result).toEqual(initializationResult());
    expect(connected.snapshots.map(snapshot => snapshot.runId)).toEqual(["run-retained"]);
    expect("event" in connected).toBe(false);
    expect(seen).toEqual(["run/started", "assistant/delta"]);
    expect(transport.requests.map(request => request.method)).toEqual(["runtime/attach", "runtime/list", "runtime/snapshot"]);
  } finally { await bounded(client.close()); }
});

test("async observers cannot interrupt replay or live event delivery", async () => {
  const seen: string[] = [];
  const failures: unknown[] = [];
  const transport = retainedRunAttachmentTransport();
  const client = new LongoAppClient(transport, {
    clientVersion: "attachment-test",
    onDiagnostic: async (_message, cause) => {
      failures.push(cause);
      throw new Error("diagnostic observer failed");
    },
  });
  const listenerFailure = new Error("event observer failed");
  client.onEvent(async () => { throw listenerFailure; });
  client.onEvent(() => new Promise<void>(() => {}));
  client.onEvent(event => seen.push(event.type));
  try {
    await bounded(client.initializeOrAttach());
    await new Promise<void>(resolve => setTimeout(resolve, 0));
    expect(seen).toEqual(["run/started", "assistant/delta"]);
    expect(failures).toEqual([listenerFailure, listenerFailure]);
  } finally { await bounded(client.close()); }
});

test("listeners registered during dispatch start with the next event", async () => {
  const client = new LongoAppClient(retainedRunAttachmentTransport(), { clientVersion: "attachment-test" });
  const seen: string[] = [];
  const observe = (event: { type: string }) => { seen.push(event.type); };
  const unsubscribe = client.onEvent(() => {
    unsubscribe();
    removeOriginal();
    client.onEvent(observe);
    removeOriginal(); // A stale handle must not remove the replacement.
  });
  const removeOriginal = client.onEvent(observe);
  try {
    await bounded(client.initializeOrAttach());
    expect(seen).toEqual(["assistant/delta"]);
  } finally { await bounded(client.close()); }
});

function retainedRunAttachmentTransport(): AttachmentTransport {
  return new AttachmentTransport((request, wire) => {
    if (request.method === "runtime/attach") {
      wire.send(attachmentEvent("initialized", 1), attachmentEvent("assistant/delta", 2),
        { jsonrpc: "2.0", id: request.id, result: initializationResult() });
    } else if (request.method === "runtime/list") {
      wire.send({ jsonrpc: "2.0", id: request.id,
        result: { runs: [{ sessionId: "session-retained", runId: "run-retained", lifecycle: "RUNNING" }] } });
    } else if (request.method === "runtime/snapshot") {
      wire.send({ jsonrpc: "2.0", id: request.id, result: {
        lifecycle: "RUNNING", sessionId: "session-retained", runId: "run-retained",
        snapshotSequence: 1, cursor: 0, events: [attachmentEvent("run/started", 1).params],
        nextCursor: -1, totalEvents: 1, complete: true,
      } });
    } else throw new Error(`Unexpected attachment request ${request.method}`);
  });
}

test("initializeOrAttach initializes a fresh Host with response and initialized in one chunk", async () => {
  const seen: string[] = [];
  const transport = new AttachmentTransport((request, wire) => {
    if (request.method === "runtime/attach") wire.send(attachmentError(request, -32001, "protocol.not-initialized"));
    else if (request.method === "initialize") {
      wire.send({ jsonrpc: "2.0", id: request.id, result: initializationResult() }, attachmentEvent("initialized", 1));
    } else throw new Error(`Unexpected fresh initialization request ${request.method}`);
  });
  const client = new LongoAppClient(transport, { clientVersion: "attachment-test" });
  client.onEvent(event => seen.push(event.type));
  try {
    const connected = await bounded(client.initializeOrAttach());
    expect(connected.result).toEqual(initializationResult());
    expect(connected.snapshots).toEqual([]);
    expect("event" in connected).toBe(false);
    expect(seen).toEqual(["initialized"]);
    expect(transport.requests.map(request => request.method)).toEqual(["runtime/attach", "initialize"]);
  } finally { await bounded(client.close()); }
});

for (const finalAttach of ["accepted", "not-initialized"] as const) {
  test(`initializeOrAttach bounds a competing initialization recovery: ${finalAttach}`, async () => {
    let probes = 0;
    const transport = new AttachmentTransport((request, wire) => {
      if (request.method === "runtime/attach") {
        if (++probes === 1 || finalAttach === "not-initialized") {
          wire.send(attachmentError(request, -32001, "protocol.not-initialized"));
        } else wire.send({ jsonrpc: "2.0", id: request.id, result: initializationResult() });
      } else if (request.method === "initialize") {
        wire.send(attachmentEvent("initialized", 1), attachmentError(request, -32002, "protocol.invalid-state"));
      } else if (request.method === "runtime/list") wire.send({ jsonrpc: "2.0", id: request.id, result: { runs: [] } });
      else throw new Error(`Unexpected competing initialization request ${request.method}`);
    });
    const client = new LongoAppClient(transport, { clientVersion: "attachment-test" });
    try {
      const connected = client.initializeOrAttach();
      if (finalAttach === "accepted") expect((await bounded(connected)).snapshots).toEqual([]);
      else await expect(bounded(connected)).rejects.toMatchObject({ reasonCode: "protocol.not-initialized" });
      expect(transport.requests.map(request => request.method)).toEqual(finalAttach === "accepted"
        ? ["runtime/attach", "initialize", "runtime/attach", "runtime/list"]
        : ["runtime/attach", "initialize", "runtime/attach"]);
      expect(new Set(transport.requests.map(request => request.id)).size).toBe(transport.requests.length);
    } finally { await bounded(client.close()); }
  });
}

for (const invalid of ["shape", "version", "capability", "reason-code-pair"] as const) {
  test(`initializeOrAttach rejects ${invalid} without a fresh initialization fallback`, async () => {
    const transport = new AttachmentTransport((request, wire) => {
      if (request.method !== "runtime/attach") throw new Error("Unexpected initialization fallback");
      if (invalid === "reason-code-pair") wire.send(attachmentError(request, -32002, "protocol.not-initialized"));
      else wire.send({ jsonrpc: "2.0", id: request.id, result: invalid === "shape" ? {}
        : invalid === "version" ? { ...initializationResult(), protocolVersion: "1" } : initializationResult() });
    });
    const client = new LongoAppClient(transport, { clientVersion: "attachment-test",
      capabilities: { ...DEFAULT_CLIENT_CAPABILITIES, questionRequests: invalid !== "capability" } });
    try {
      await expect(bounded(client.initializeOrAttach())).rejects.toMatchObject({ reasonCode: {
        shape: "client.result-invalid", version: "client.version-mismatch",
        capability: "client.capability-escalation", "reason-code-pair": "protocol.not-initialized",
      }[invalid] });
      expect(transport.requests.map(request => request.method)).toEqual(["runtime/attach"]);
      expect(transport.closed).toBe(true);
    } finally { await bounded(client.close()); }
  });
}

test("initializeOrAttach rejects fresh initialization contradicted by old process events", async () => {
  const transport = new AttachmentTransport((request, wire) => {
    if (request.method === "runtime/attach") wire.send(attachmentError(request, -32001, "protocol.not-initialized"));
    else if (request.method === "initialize") {
      wire.send(attachmentEvent("initialized", 1), { jsonrpc: "2.0", id: request.id, result: initializationResult() });
    } else throw new Error(`Unexpected contradictory startup request ${request.method}`);
  });
  const client = new LongoAppClient(transport, { clientVersion: "attachment-test" });
  try {
    await expect(bounded(client.initializeOrAttach())).rejects.toMatchObject({ reasonCode: "client.initialized-order-invalid" });
    expect(transport.requests.map(request => request.method)).toEqual(["runtime/attach", "initialize"]);
  } finally { await bounded(client.close()); }
});

for (const delivery of ["response-chunk", "after-ready"] as const) {
  test(`initializeOrAttach never ignores initialized after the attach response: ${delivery}`, async () => {
    const transport = new AttachmentTransport((request, wire) => {
      if (request.method === "runtime/attach") {
        const response = { jsonrpc: "2.0", id: request.id, result: initializationResult() };
        wire.send(...(delivery === "response-chunk" ? [response, attachmentEvent("initialized", 1)] : [response]));
      } else if (request.method === "runtime/list") wire.send({ jsonrpc: "2.0", id: request.id, result: { runs: [] } });
      else throw new Error(`Unexpected post-attach request ${request.method}`);
    });
    const client = new LongoAppClient(transport, { clientVersion: "attachment-test" });
    try {
      if (delivery === "response-chunk") {
        await expect(bounded(client.initializeOrAttach())).rejects.toMatchObject({ reasonCode: "client.initialized-order-invalid" });
      } else {
        await bounded(client.initializeOrAttach());
        transport.send(attachmentEvent("initialized", 1));
        await expect(bounded(client.waitUntilClosed())).rejects.toMatchObject({ reasonCode: "client.initialized-order-invalid" });
      }
      expect(transport.requests.some(request => request.method === "initialize")).toBe(false);
      expect(transport.closed).toBe(true);
    } finally { await bounded(client.close()); }
  });
}

for (const reply of ["metadata", "not-initialized"] as const) {
  test(`close during initializeOrAttach prevents the next request after ${reply}`, async () => {
    const requested = deferred<void>(), releaseResponse = deferred<void>();
    const closeEntered = deferred<void>(), releaseClose = deferred<void>();
    const transport = new AttachmentTransport(async (request, wire) => {
      requested.resolve();
      await releaseResponse.promise;
      wire.send(reply === "metadata" ? { jsonrpc: "2.0", id: request.id, result: initializationResult() }
        : attachmentError(request, -32001, "protocol.not-initialized"));
    });
    let physicalClose: Promise<TransportExit> | undefined;
    const owned: AppByteTransport = {
      readable: transport.readable,
      write: bytes => transport.write(bytes),
      close: () => physicalClose ??= (async () => {
        closeEntered.resolve(); await releaseClose.promise; return transport.close();
      })(),
    };
    const client = new LongoAppClient(owned, { clientVersion: "attachment-test" });
    const outcome = client.initializeOrAttach().then(() => ({ kind: "success" as const }),
      (failure: unknown) => ({ kind: "failure" as const, failure }));
    try {
      await bounded(requested.promise);
      const closing = client.close();
      await bounded(closeEntered.promise);
      releaseResponse.resolve();
      expect((await bounded(outcome)).kind).toBe("failure");
      expect(() => client.request("session/authority", {})).toThrow(expect.objectContaining({ reasonCode: "client.invalid-state" }));
      expect(transport.requests.map(request => request.method)).toEqual(["runtime/attach"]);
      releaseClose.resolve();
      await bounded(closing);
      expect(transport.closeCalls).toBe(1);
    } finally {
      releaseResponse.resolve(); releaseClose.resolve(); await bounded(client.close());
    }
  });
}

function initializationWithProfile(patch: Readonly<Record<string, unknown>>): unknown {
  const result = initializationResult();
  return {
    ...result,
    productHost: {
      ...result.productHost,
      modelProfiles: [{ ...result.productHost.modelProfiles[0]!, ...patch }],
    },
  };
}

async function startActiveRun(client: LongoAppClient): Promise<void> {
  await bounded(client.initialize());
  const started = await bounded(client.startRun({
    prompt: plainPromptSubmission("Start the control fixture."),
    inputId: "input-start",
    sessionId: "",
    intent: "NORMAL",
    approvalPolicy: "REQUEST_APPROVAL",
    metadata: {},
  }));
  expect(started.runId).toBe("run-fixture");
}

type AttachmentRequest = { readonly id: string; readonly method: string; readonly params: Readonly<Record<string, unknown>> };

class AttachmentTransport implements AppByteTransport {
  readonly readable = this.readFrames();
  readonly requests: AttachmentRequest[] = [];
  closeCalls = 0;
  closed = false;
  private readonly frames: Uint8Array[] = [];
  private wake: (() => void) | undefined;
  constructor(private readonly accept: (request: AttachmentRequest, wire: AttachmentTransport) => void | Promise<void>) {}
  async write(bytes: Uint8Array): Promise<void> {
    if (this.closed) throw new AppTransportClosed("Attachment fixture transport is closed");
    const request = JSON.parse(new TextDecoder().decode(bytes)) as AttachmentRequest;
    this.requests.push(request); await this.accept(request, this);
  }
  send(...values: unknown[]): void {
    this.frames.push(new TextEncoder().encode(values.map(value => JSON.stringify(value)).join("\n") + "\n"));
    this.signal();
  }
  async close(): Promise<TransportExit> {
    if (!this.closed) { this.closeCalls++; this.closed = true; this.signal(); }
    return { code: 0, signal: null };
  }
  private signal(): void { const wake = this.wake; this.wake = undefined; wake?.(); }
  private async *readFrames(): AsyncGenerator<Uint8Array> {
    for (;;) {
      const frame = this.frames.shift();
      if (frame !== undefined) yield frame;
      else if (this.closed) return;
      else await new Promise<void>(resolve => { this.wake = resolve; });
    }
  }
}

function attachmentError(request: AttachmentRequest, rpcCode: number, reasonCode: string): unknown {
  return { jsonrpc: "2.0", id: request.id, error: { code: rpcCode, message: "Original startup outcome", data: { reasonCode } } };
}

function attachmentEvent(type: "initialized" | "run/started" | "assistant/delta", sequence: number) {
  return { jsonrpc: "2.0", method: "run/event", params: {
    schemaVersion: 1, eventId: `${type.replace("/", "_")}-${sequence}`, sessionId: type === "initialized" ? "" : "session-retained",
    runId: type === "initialized" ? "" : "run-retained", turnId: "", toolCallId: "", sequence,
    occurredAt: "2026-10-28T00:00:00Z", type, authoritative: type === "initialized",
    data: type === "run/started" ? { state: "RUNNING" } : type === "assistant/delta" ? { text: "retained live delta" } : {},
  } };
}

class LifecycleTransport implements AppByteTransport {
  readonly readable: AsyncIterable<Uint8Array>;
  readonly responseConsumed = deferred<void>();
  readonly inputIds: string[] = [];
  writes = 0;
  closeCalls = 0;
  closed = false;
  private readonly frames: Uint8Array[] = [];
  private wake: (() => void) | undefined;

  constructor(
    private readonly includeInitialized: boolean,
    private readonly receiptInputId?: string,
    private readonly overrides: {
      readonly initializeResult?: unknown;
      readonly responses?: Readonly<Record<string, unknown>>;
    } = {},
  ) {
    this.readable = this.framesAsBytes();
  }

  async write(bytes: Uint8Array): Promise<void> {
    if (this.closed) throw new AppTransportClosed("Fixture transport is closed");
    const request = JSON.parse(new TextDecoder().decode(bytes)) as {
      readonly id: string;
      readonly method: string;
      readonly params: Readonly<Record<string, unknown>>;
    };
    this.writes++;
    if (typeof request.params.inputId === "string") this.inputIds.push(request.params.inputId);
    const response = this.overrides.responses?.[request.method];
    if (response !== undefined) {
      this.send({ jsonrpc: "2.0", id: request.id, result: response });
      return;
    }
    if (request.method === "run/start") {
      this.send({
        jsonrpc: "2.0",
        id: request.id,
        result: { runId: "run-fixture", inputId: request.params.inputId, outcome: "STARTED" },
      });
      this.send({
        jsonrpc: "2.0",
        method: "run/event",
        params: {
          schemaVersion: 1, eventId: "event_run_1", sessionId: "", runId: "run-fixture",
          turnId: "", toolCallId: "", sequence: 1, occurredAt: "2026-10-28T00:00:00Z",
          type: "run/started", authoritative: false, data: { state: "RUNNING" },
        },
      });
      return;
    }
    if (request.method === "run/steer" || request.method === "run/followUp") {
      this.send({
        jsonrpc: "2.0",
        id: request.id,
        result: {
          accepted: true, reason: "accepted", placement: "FOLLOW_UP",
          inputId: this.receiptInputId ?? request.params.inputId,
        },
      });
      return;
    }
    if (request.method !== "initialize") throw new Error("Unexpected fixture request");
    this.send({
      jsonrpc: "2.0", id: request.id,
      result: this.overrides.initializeResult ?? initializationResult(),
    });
    if (this.includeInitialized) {
      this.send({
        jsonrpc: "2.0",
        method: "run/event",
        params: {
          schemaVersion: 1,
          eventId: "event_runtime_1",
          sessionId: "",
          runId: "",
          turnId: "",
          toolCallId: "",
          sequence: 1,
          occurredAt: "2026-10-28T00:00:00Z",
          type: "initialized",
          authoritative: true,
          data: {},
        },
      });
    }
  }

  async close(): Promise<TransportExit> {
    this.closeCalls++;
    this.closed = true;
    this.signal();
    return { code: 0, signal: null };
  }

  private send(value: unknown): void {
    this.frames.push(new TextEncoder().encode(JSON.stringify(value) + "\n"));
    this.signal();
  }

  private signal(): void {
    const wake = this.wake;
    this.wake = undefined;
    wake?.();
  }

  private async *framesAsBytes(): AsyncGenerator<Uint8Array> {
    while (true) {
      const bytes = this.frames.shift();
      if (bytes !== undefined) {
        yield bytes;
        // The consumer requested its next chunk after handling this complete frame.
        this.responseConsumed.resolve();
      } else if (this.closed) {
        return;
      } else {
        await new Promise<void>((resolve) => { this.wake = resolve; });
      }
    }
  }
}

function initializationResult(): InitializeResult {
  return {
    protocolVersion: "2",
    runtimeVersion: "lifecycle-fixture",
    lifecycle: "multi-task-process",
    retainedRunIds: [],
    negotiated: { ...DEFAULT_CLIENT_CAPABILITIES },
    capabilities: {
      ...DEFAULT_CLIENT_CAPABILITIES,
      planRuns: true,
      projectCatalog: true,
      sessionList: true,
      sessionRename: true,
      sessionArchive: true,
      sessionDelete: true,
      sessionLineage: true,
      sessionFork: true,
      sessionModelProfileFork: true,
      sessionHistoricalFork: true,
      sessionRecovery: true,
      deliveryRecovery: true,
      sessionTranscript: true,
      sessionInputs: true,
      sessionRunEvidence: true,
      productState: true,
      taskBrief: true,
      gitDelivery: true,
      workspaceChangeRevert: true,
      productArtifacts: true,
      workspaceReferences: true,
      workspaceFilePreview: true,
      agentSkills: true,
      providerStatus: true,
      managedWorktrees: true,
      interactiveTerminals: true,
      steer: true,
      followUp: true,
      parallelRuns: true,
      maxFrameBytes: 1_048_576,
      maxArtifactPageBytes: 65_536,
      maxDiffEntries: 256,
      maxProjectListEntries: 32,
      maxProjectSessionEntries: 12,
      maxSessionListEntries: 100,
      maxSessionLineageEntries: 512,
      maxSessionTranscriptItems: 512,
      maxSessionRunEvidenceItems: 128,
      maxProductArtifactBytes: 16_777_216,
      maxProductArtifactChunkBytes: 262_144,
      maxProductArtifactPageBytes: 65_536,
      maxProductArtifactContextBytes: 2_097_152,
      maxWorkspaceReferenceResults: 100,
      maxWorkspacePreviewBytes: 262_144,
      maxWorkspacePreviewLines: 1_000,
      maxGitDeliveryFiles: 256,
      maxSkillResults: 100,
      maxActiveSkills: 8,
      maxSkillContextBytes: 2_097_152,
      maxActiveRuns: 8,
      maxProcessRuns: 256,
      maxTerminalSessions: 4,
      maxTerminalReadCharacters: 65_536,
      maxTerminalWriteCharacters: 65_536,
      maxTerminalRetainedCharacters: 1_048_576,
    },
    productHost: {
      available: true,
      workspaceName: "lifecycle-fixture",
      workspacePath: "/tmp/longo-client-lifecycle",
      repository: false,
      repositoryRoot: "",
      branch: "",
      dirtyKnown: true,
      dirty: false,
      provider: "fixture",
      model: "fixture-model",
      reasoningEffort: "",
      defaultModelProfileId: "fixture-profile",
      modelProfiles: [{
        profileId: "fixture-profile",
        provider: "fixture",
        model: "fixture-model",
        reasoningEffort: "",
        maxOutputTokens: 1_024,
        capabilities: {
          contextWindowTokens: 65_536,
          contextWindowMode: "SHARED",
          promptCacheMode: "NONE",
          inputModalities: ["TEXT"],
        },
        pricing: {
          available: false,
          currency: "",
          inputPerMillion: "",
          cacheReadPerMillion: "",
          cacheWritePerMillion: "",
          outputPerMillion: "",
          catalogRevision: "",
          source: "",
          rateMode: "UNKNOWN",
        },
      }],
    },
  };
}

function deferred<T>(): { promise: Promise<T>; resolve: (value: T) => void } {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((accepted) => { resolve = accepted; });
  return { promise, resolve };
}

async function bounded<T>(promise: Promise<T>): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try {
    return await Promise.race([
      promise,
      new Promise<never>((_, reject) => {
        timer = setTimeout(() => reject(new Error("Lifecycle promise did not settle within 2 seconds")), 2_000);
      }),
    ]);
  } finally {
    if (timer !== undefined) clearTimeout(timer);
  }
}
