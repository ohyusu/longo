import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState, useSyncExternalStore } from "react";
import {
  AppRequestNotSent,
  DEFAULT_CLIENT_CAPABILITIES,
  type AppByteTransport,
  type InitializeResult,
} from "@ohyusu/longo-app-client/client";
import { createAppRuntime, type LegacyAppRuntime } from "@/app/bootstrap/create-app-runtime";
import { GitDeliveryDialog } from "@/product/review/git-delivery-dialog";
import { AppWebSocketTransport } from "@/transport/app-websocket-transport";

const SESSION = "session-git-wire";
const RUN = "run-git-wire";
const WHEN = "2026-11-16T00:00:00Z";
const operation = {
  commit: { method: "delivery/git/commit", button: "确认提交", reconcile: "核对提交结果" },
  push: { method: "delivery/git/push", button: "推送到 /owned/remote.git", reconcile: "核对远端" },
  pullRequest: { method: "delivery/git/pull-request/create", button: "创建拉取请求", reconcile: "核对 GitHub" },
} as const;
type Operation = keyof typeof operation;
type FailureMode = "remote-error" | "not-sent" | "closed" | "unknown";
type WireRequest = { id: string; method: string; params: Record<string, unknown> };

beforeEach(() => {
  vi.stubEnv("DEV", false);
  window.sessionStorage.clear();
});
afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
  window.sessionStorage.clear();
});

for (const kind of Object.keys(operation) as Operation[]) {
  test(`${kind}: a sent request with an internal-error response must reconcile before another write`, async () => {
    await withRuntime(kind, "remote-error", async (runtime, wire) => {
      render(<Delivery runtime={runtime} />);
      await userEvent.click(screen.getByRole("button", { name: operation[kind].button }));
      await waitFor(() => expect(wire.writes()).toHaveLength(1));
      await waitFor(() => expect(view(runtime, kind).error.length).toBeGreaterThan(0));
      const retry = screen.queryByRole("button", { name: operation[kind].button });
      if (retry !== null) await userEvent.click(retry);
      console.info("git-wire-observation", JSON.stringify({ kind, sentWrites: wire.writes().length,
        rpcIds: wire.writes().map((request) => request.id),
        operationIds: wire.writes().map((request) => request.params.operationId),
        reconciliations: wire.reconciliations().length }));
      // This is the real serialized client path. Reusing the business operationId
      // still creates a new RPC id, outside the original RequestLedger entry.
      expect(wire.writes()).toHaveLength(1);
      expect(retry).toBeNull();
      expect(view(runtime, kind).phase).toBe("unconfirmed");
      const previewCount = wire.requests.filter((request) => request.method === "delivery/git/preview").length;
      await userEvent.click(screen.getByRole("button", { name: "关闭" }));
      await userEvent.click(screen.getByRole("button", { name: "Reopen Git delivery" }));
      expect(screen.getByRole("button", { name: operation[kind].reconcile })).toBeDefined();
      expect(wire.requests.filter((request) => request.method === "delivery/git/preview")).toHaveLength(previewCount);
      const actions = runtime.actions.gitDelivery!;
      expect(await attemptWrite(runtime, kind)).toBe(false);
      expect(await actions.preview(SESSION, RUN)).toBe(false);
      if (kind === "push") expect(await actions.previewPush!()).toBe(false);
      if (kind === "pullRequest") expect(await actions.previewPullRequest!()).toBe(false);
      expect(view(runtime, kind).operationId).toBe(wire.writes()[0]!.params.operationId);

      // A failed observation cannot turn an uncertain write back into a new preview.
      wire.failNextReconcile = true;
      await userEvent.click(screen.getByRole("button", { name: operation[kind].reconcile }));
      await waitFor(() => expect(wire.reconciliations()).toHaveLength(1));
      await waitFor(() => expect(view(runtime, kind).phase).toBe("unconfirmed"));
      expect(await actions.preview(SESSION, RUN)).toBe(false);
      await userEvent.click(screen.getByRole("button", { name: operation[kind].reconcile }));
      await waitFor(() => expect(wire.reconciliations()).toHaveLength(2));
      await waitFor(() => expect(view(runtime, kind).result?.outcome).toBe("UNKNOWN"));
      for (const request of wire.reconciliations()) {
        expect(request.params.operationId).toBe(wire.writes()[0]!.params.operationId);
      }
      expect(await actions.preview(SESSION, RUN)).toBe(false);
      expect(await attemptWrite(runtime, kind)).toBe(false);
      expect(wire.writes()).toHaveLength(1);
    });
  });
}

for (const kind of Object.keys(operation) as Operation[]) {
  test(`${kind}: proven not-sent remains explicitly retryable with its original business identity`, async () => {
  await withRuntime(kind, "not-sent", async (runtime, wire) => {
    render(<Delivery runtime={runtime} />);
    await userEvent.click(screen.getByRole("button", { name: operation[kind].button }));
    await waitFor(() => expect(wire.attempts).toHaveLength(1));
    await waitFor(() => expect(view(runtime, kind).error.length).toBeGreaterThan(0));
    expect(wire.writes()).toHaveLength(0);
    await userEvent.click(screen.getByRole("button", { name: operation[kind].button }));
    await waitFor(() => expect(wire.writes()).toHaveLength(1));
    expect(wire.attempts[1]!.id).not.toBe(wire.attempts[0]!.id);
    expect(wire.attempts[1]!.params).toEqual(wire.attempts[0]!.params);
    expect(wire.reconciliations()).toHaveLength(0);
  });
});
}

test("connection loss after sending cannot dispatch a second Push through the closed client", async () => {
  await withRuntime("push", "closed", async (runtime, wire) => {
    render(<Delivery runtime={runtime} />);
    await userEvent.click(screen.getByRole("button", { name: operation.push.button }));
    await waitFor(() => expect(view(runtime, "push").error.length).toBeGreaterThan(0));
    expect(wire.writes()).toHaveLength(1);
    expect(await runtime.actions.gitDelivery!.push!()).toBe(false);
    expect(wire.writes()).toHaveLength(1);
  });
});

test("an authoritative UNKNOWN Push already selects read-only reconciliation", async () => {
  await withRuntime("push", "unknown", async (runtime, wire) => {
    render(<Delivery runtime={runtime} />);
    await userEvent.click(screen.getByRole("button", { name: operation.push.button }));
    await waitFor(() => expect(screen.queryByRole("button", { name: operation.push.button })).toBeNull());
    await userEvent.click(screen.getByRole("button", { name: operation.push.reconcile }));
    await waitFor(() => expect(wire.reconciliations()).toHaveLength(1));
    expect(wire.reconciliations()[0]!.params).toEqual(wire.writes()[0]!.params);
    expect(wire.writes()).toHaveLength(1);
  });
});

function Delivery({ runtime }: { runtime: LegacyAppRuntime }) {
  const [open, setOpen] = useState(true);
  const snapshot = useSyncExternalStore(
    (listener) => runtime.projection.subscribe(listener),
    () => runtime.projection.getSnapshot(),
  );
  const actions = runtime.actions.gitDelivery!;
  // Workbench opens the retained dialog before asking preview to refresh it.
  return <>
    {!open && <button onClick={() => { setOpen(true); void actions.preview(SESSION, RUN); }}>Reopen Git delivery</button>}
    {open && <GitDeliveryDialog open onOpenChange={setOpen} delivery={snapshot.gitDelivery}
    onCommit={actions.commit} onRefresh={() => actions.preview(SESSION, RUN)} onReconcile={actions.reconcile}
    onPush={actions.push} onReconcilePush={actions.reconcilePush}
    onCreatePullRequest={actions.createPullRequest} onReconcilePullRequest={actions.reconcilePullRequest} />}
  </>;
}

function attemptWrite(runtime: LegacyAppRuntime, kind: Operation) {
  const actions = runtime.actions.gitDelivery!;
  return kind === "commit" ? actions.commit("Reviewed change")
    : kind === "push" ? actions.push!()
    : actions.createPullRequest!("Reviewed change", "Review the change", false);
}

function view(runtime: LegacyAppRuntime, kind: Operation) {
  const delivery = runtime.projection.getSnapshot().gitDelivery;
  return kind === "commit" ? delivery : delivery[kind];
}

async function withRuntime(kind: Operation, mode: FailureMode,
  body: (runtime: LegacyAppRuntime, wire: DeliveryWire) => Promise<void>) {
  const wire = new DeliveryWire(kind, mode);
  vi.spyOn(AppWebSocketTransport, "connect").mockImplementation(async ({ onState }) => {
    onState?.({ status: "ready", epoch: "E".repeat(22), sequence: 0 });
    return wire as unknown as AppWebSocketTransport;
  });
  try {
    const runtime = await bounded(createAppRuntime({ host: "browser", initialSessionId: SESSION }));
    if (!("actions" in runtime)) throw new Error("Fixture did not select the local product runtime");
    const actions = runtime.actions.gitDelivery!;
    expect(await bounded(actions.preview(SESSION, RUN))).toBe(true);
    if (kind !== "commit") expect(await bounded(actions.commit("Reviewed change"))).toBe(true);
    if (kind === "push") expect(await bounded(actions.previewPush!())).toBe(true);
    if (kind === "pullRequest") expect(await bounded(actions.previewPullRequest!())).toBe(true);
    wire.armed = true;
    await body(runtime, wire);
  } finally {
    await wire.close();
    await bounded(wire.readerExited);
  }
}

class DeliveryWire implements AppByteTransport {
  readonly readable = this.readFrames();
  readonly requests: WireRequest[] = [];
  readonly attempts: WireRequest[] = [];
  private finishReader!: () => void;
  readonly readerExited = new Promise<void>((resolve) => { this.finishReader = resolve; });
  private frames: Uint8Array[] = [];
  private wake: (() => void) | undefined;
  private closed = false;
  armed = false;
  failNextReconcile = false;
  constructor(private readonly kind: Operation, private readonly mode: FailureMode) {}

  writes() { return this.requests.filter((request) => request.method === operation[this.kind].method); }
  reconciliations() {
    return this.requests.filter((request) => request.method === operation[this.kind].method.replace(/\/(commit|create)$/u, "") + "/reconcile");
  }

  async write(bytes: Uint8Array) {
    if (this.closed) throw new Error("Owned fixture transport closed");
    const request = JSON.parse(new TextDecoder().decode(bytes)) as WireRequest;
    const attempted = this.armed && request.method === operation[this.kind].method;
    if (attempted) {
      this.attempts.push(request);
      if (this.mode === "not-sent" && this.attempts.length === 1) throw new AppRequestNotSent("Queue admission rejected before send");
    }
    this.requests.push(request);
    if (this.failNextReconcile && request.method.endsWith("/reconcile")) {
      this.failNextReconcile = false;
      this.send({ jsonrpc: "2.0", id: request.id, error: { code: -32603,
        message: "Original operation still cannot be observed", data: { reasonCode: "protocol.internal-error" } } });
      return;
    }
    if (attempted && this.mode === "closed") { await this.close(); return; }
    if (attempted && this.mode === "remote-error") {
      this.send({ jsonrpc: "2.0", id: request.id, error: { code: -32603,
        message: "The runtime could not confirm delivery after dispatch", data: { reasonCode: "protocol.internal-error" } } });
      return;
    }
    const params = request.params;
    let result: unknown;
    switch (request.method) {
      case "runtime/attach":
        this.send({ jsonrpc: "2.0", id: request.id, error: { code: -32001,
          message: "Fresh fixture Host is not initialized", data: { reasonCode: "protocol.not-initialized" } } });
        return;
      case "initialize":
        result = initialization();
        this.reply(request, result);
        this.send({ jsonrpc: "2.0", method: "run/event", params: {
          schemaVersion: 1, eventId: "git-wire-initialized", sessionId: "", runId: "", turnId: "", toolCallId: "",
          sequence: 1, occurredAt: WHEN, type: "initialized", authoritative: true, data: {},
        } });
        return;
      case "session/authority":
        result = { available: false, mode: "UNAVAILABLE", intentVersion: "", defaultCreateRequest: {} }; break;
      case "session/list":
        result = { sessions: [{ sessionId: SESSION, title: "Git wire task", updatedAt: WHEN, messageCount: 2,
          provider: "fixture", model: "fixture", reasoningEffort: "", maxOutputTokens: 1_024,
          completion: "COMPLETED", continuation: "NORMAL", forkedFromSessionId: "", forkedFromVersion: 0,
          taskOutcome: "CHANGES_READY", executionEnvironment: "LOCAL" }], nextCursor: "", totalSessions: 1 }; break;
      case "session/open":
        result = { sessionId: SESSION,
          transcript: { sessionId: SESSION, found: false, snapshotVersion: 0, beforeSequence: 0,
            items: [], hasMore: false, nextBeforeSequence: 0 }, inputs: { sessionId: SESSION, items: [] },
          brief: { sessionId: SESSION, revision: 0, objective: "", successCriteria: [], constraints: [], updatedAt: "" },
          criterionEvidence: { sessionId: SESSION, briefRevision: 0, runId: "", criteria: [] },
          evidence: { sessionId: SESSION, found: false, snapshotVersion: 0, beforeVersion: 0,
            items: [], hasMore: false, nextBeforeVersion: 0 } }; break;
      case "delivery/git/preview":
        result = { ...localTarget(false), outcome: "READY", sessionId: SESSION, runId: RUN, branch: "main",
          headOid: "1".repeat(40), treeOid: "2".repeat(40), previewDigest: "3".repeat(64),
          suggestedMessage: "Reviewed change", verificationKind: "TEST",
          files: [{ path: "file.txt", status: "MODIFIED", additions: 1, deletions: 1 }], receipt: [], reasonCode: "", explanation: "" }; break;
      case "delivery/git/commit":
        result = { ...localTarget(true), outcome: "COMMITTED", operationId: params.operationId,
          sessionId: SESSION, runId: RUN, currentHeadOid: "4".repeat(40), reasonCode: "", explanation: "",
          receipt: [{ operationId: params.operationId, sessionId: SESSION, runId: RUN, commitOid: "4".repeat(40),
            parentOid: "1".repeat(40), treeOid: "2".repeat(40), branch: "main", message: params.message, committedAt: WHEN }] }; break;
      case "delivery/git/push/preview":
        result = { outcome: "READY", sessionId: SESSION, runId: RUN, remote: "origin", remoteLocation: "/owned/remote.git",
          branch: "main", remoteRef: "refs/heads/main", localOid: "4".repeat(40), remoteOid: "1".repeat(40),
          previewDigest: "5".repeat(64), receipt: [], reasonCode: "", explanation: "" }; break;
      case "delivery/git/pull-request/preview":
        result = { outcome: "READY", sessionId: SESSION, runId: RUN, host: "github.com", repository: "owned/fixture",
          baseBranch: "main", headBranch: "reviewed", commitOid: "4".repeat(40), previousRequestNumber: 0,
          suggestedTitle: "Reviewed change", suggestedBody: "Review the change", previewDigest: "6".repeat(64),
          receipt: [], reasonCode: "", explanation: "" }; break;
      case "delivery/git/reconcile":
        result = { ...localTarget(false), outcome: "UNKNOWN", ...identity(params), currentHeadOid: "1".repeat(40),
          receipt: [], reasonCode: "git.commit-outcome-unknown", explanation: "Original operation still unresolved" }; break;
      case "delivery/git/push":
      case "delivery/git/push/reconcile":
        result = { outcome: "UNKNOWN", ...identity(params), currentRemoteOid: "1".repeat(40), receipt: [],
          reasonCode: "git.push-outcome-unknown", explanation: "Original operation still unresolved" }; break;
      case "delivery/git/pull-request/create":
      case "delivery/git/pull-request/reconcile":
        result = { outcome: "UNKNOWN", ...identity(params), receipt: [],
          reasonCode: "git.pull-request-outcome-unknown", explanation: "Original operation still unresolved" }; break;
      default: throw new Error("Unexpected wire request " + request.method);
    }
    this.reply(request, result);
  }

  async close() { this.closed = true; this.signal(); return { code: 0, signal: null }; }
  private reply(request: WireRequest, result: unknown) { this.send({ jsonrpc: "2.0", id: request.id, result }); }
  private send(frame: unknown) { this.frames.push(Uint8Array.from(new TextEncoder().encode(JSON.stringify(frame) + "\n"))); this.signal(); }
  private signal() { const wake = this.wake; this.wake = undefined; wake?.(); }
  private async *readFrames(): AsyncGenerator<Uint8Array> {
    try {
      while (true) {
        const frame = this.frames.shift();
        if (frame !== undefined) yield frame;
        else if (this.closed) return;
        else await new Promise<void>((resolve) => { this.wake = resolve; });
      }
    } finally { this.finishReader(); }
  }
}

function identity(params: Record<string, unknown>) {
  return { operationId: params.operationId, sessionId: SESSION, runId: RUN };
}
function localTarget(deliveryComplete: boolean) {
  return {
    targetHandoff: { kind: "LOCAL", status: "NOT_REQUIRED", targetBranch: "", observedHeadOid: "", observedTreeOid: "", reasonCode: "", explanation: "" },
    targetVerification: { status: "NOT_REQUIRED", attemptId: "", verifierSpecRef: "", originalCommandDigest: "", targetTreeOid: "", expectedWorkspaceDigest: "", observedWorkspaceDigest: "", evidenceRef: "", reasonCode: "", explanation: "" },
    deliveryComplete,
  } as const;
}
function initialization(): InitializeResult {
  return {
    protocolVersion: "2", runtimeVersion: "git-wire", lifecycle: "multi-task-process", retainedRunIds: [],
    negotiated: { ...DEFAULT_CLIENT_CAPABILITIES }, capabilities: {
      ...DEFAULT_CLIENT_CAPABILITIES, planRuns: false, projectCatalog: false, sessionList: true,
      sessionRename: false, sessionArchive: false, sessionDelete: false, sessionLineage: false, sessionFork: false,
      sessionModelProfileFork: false, sessionHistoricalFork: false, sessionRecovery: false, deliveryRecovery: false,
      sessionTranscript: true, sessionInputs: true, sessionRunEvidence: true, productState: false, taskBrief: true,
      gitDelivery: true, workspaceChangeRevert: false, productArtifacts: false, workspaceReferences: false,
      workspaceFilePreview: false, agentSkills: false, providerStatus: false, managedWorktrees: false,
      interactiveTerminals: false, steer: false, followUp: false, parallelRuns: false,
      maxFrameBytes: 1_048_576, maxArtifactPageBytes: 65_536, maxDiffEntries: 256, maxProjectListEntries: 32,
      maxProjectSessionEntries: 12, maxSessionListEntries: 100, maxSessionLineageEntries: 512,
      maxSessionTranscriptItems: 512, maxSessionRunEvidenceItems: 128, maxProductArtifactBytes: 16_777_216,
      maxProductArtifactChunkBytes: 262_144, maxProductArtifactPageBytes: 65_536, maxProductArtifactContextBytes: 2_097_152,
      maxWorkspaceReferenceResults: 100, maxWorkspacePreviewBytes: 262_144, maxWorkspacePreviewLines: 1_000,
      maxGitDeliveryFiles: 256, maxSkillResults: 100, maxActiveSkills: 8, maxSkillContextBytes: 2_097_152,
      maxActiveRuns: 1, maxProcessRuns: 256, maxTerminalSessions: 4, maxTerminalReadCharacters: 65_536,
      maxTerminalWriteCharacters: 65_536, maxTerminalRetainedCharacters: 1_048_576,
    },
    productHost: { available: false, workspaceName: "", workspacePath: "", repository: false, repositoryRoot: "",
      branch: "", dirtyKnown: false, dirty: false, provider: "", model: "", reasoningEffort: "", defaultModelProfileId: "", modelProfiles: [] },
  };
}
async function bounded<T>(promise: Promise<T>): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  try { return await Promise.race([promise, new Promise<never>((_, reject) => {
    timer = setTimeout(() => reject(new Error("Git wire fixture exceeded 3 seconds")), 3_000);
  })]); } finally { if (timer !== undefined) clearTimeout(timer); }
}
