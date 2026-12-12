import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { describe, expect, test } from "bun:test";
import { parseApprovalReceipt } from "../src/approval-evidence.js";
import type { AppEvent, WorkspaceRevertPreviewResult } from "../../protocol/generated/app-protocol.js";
import {
  APP_ERROR_REASONS,
  AppRequestNotSent,
  LongoAppClient,
  decodeJsonLines,
  parseApprovalEvidence,
  parseJsonFrame,
  parseTerminalUsageEvidence,
  plainPromptSubmission,
  spawnAppServer,
  type AppByteTransport,
  type TransportExit,
} from "../src/index.js";

const ENCODER = new TextEncoder();
const DECODER = new TextDecoder();
const GOLDEN = JSON.parse(readFileSync(new URL(
  "../../protocol/golden/app-protocol-v2-corpus.json",
  import.meta.url,
), "utf8")) as GoldenCorpus;

describe("Longo TypeScript app client", () => {
  test("V2 rejects a V1 initialize response before any Session request", async () => {
    const methods: string[] = [];
    const transport = new MemoryTransport(async request => {
      methods.push(String(request.method));
      expect(request.method).toBe("initialize");
      expect((request.params as { protocolVersion: string }).protocolVersion).toBe("2");
      respondInitialize(transport, request, false, true, true, true, productHost(), "1");
    });
    const client = new LongoAppClient(transport, { clientVersion: "v2-version-rejection" });
    await expect(client.initialize()).rejects.toMatchObject({ reasonCode: "client.version-mismatch" });
    expect(() => client.request("session/authority", {})).toThrow(expect.objectContaining({ reasonCode: "client.invalid-state" }));
    expect(methods).toEqual(["initialize"]);
    await client.close();
  });

  test("decodes fragmented UTF-8 and CRLF without changing content", async () => {
    const encoded = ENCODER.encode(
      "{\"text\":\"A😀B\"}\r\n{\"next\":true}\n",
    );
    async function* fragments(): AsyncGenerator<Uint8Array> {
      for (let index = 0; index < encoded.length; index++) {
        yield encoded.slice(index, index + 1);
      }
    }
    const values: unknown[] = [];
    for await (const frame of decodeJsonLines(fragments())) {
      values.push(parseJsonFrame(frame));
    }
    expect(values).toEqual([{ text: "A😀B" }, { next: true }]);
    expect(() => parseJsonFrame(ENCODER.encode(
      "{\"same\":1,\"\\u0073ame\":2}",
    ))).toThrow(expect.objectContaining({
      reasonCode: "client.frame-duplicate-key",
    }));
  });

  test("reattaches from validated same-epoch initialization without a second initialize request", async () => {
    const firstTransport = new MemoryTransport(async (request) => {
      if (request.method !== "initialize") throw new Error("Unexpected fixture request");
      respondInitialize(firstTransport, request);
    });
    const first = new LongoAppClient(firstTransport, { clientVersion: "typescript-test" });
    const authoritative = (await first.initialize()).result;
    await first.close();

    let writes = 0;
    const resumedTransport = new MemoryTransport(async () => {
      writes += 1;
    });
    const resumed = new LongoAppClient(resumedTransport, { clientVersion: "typescript-test" });
    expect(resumed.resumeInitialization(structuredClone(authoritative))).toEqual(authoritative);
    expect(writes).toBe(0);
    expect(() => resumed.resumeInitialization(authoritative)).toThrow(
      expect.objectContaining({ reasonCode: "client.invalid-state" }),
    );
    await resumed.close();

    const invalid = new LongoAppClient(
      new MemoryTransport(async () => undefined),
      { clientVersion: "typescript-test" },
    );
    expect(() => invalid.resumeInitialization({})).toThrow(
      expect.objectContaining({ reasonCode: "client.result-invalid" }),
    );
    await invalid.close();
  });

  test("rebuilds an active Java Run snapshot before joining buffered live events", async () => {
    const firstTransport = new MemoryTransport(async (request) => {
      if (request.method !== "initialize") throw new Error("Unexpected fixture request");
      respondInitialize(firstTransport, request);
    });
    const first = new LongoAppClient(firstTransport, { clientVersion: "typescript-test" });
    const authoritative = (await first.initialize()).result;
    await first.close();

    const runId = "run-reattached";
    const snapshotEvents = [
      eventParams("run/started", runId, 1, { state: "RUNNING" }, false),
      eventParams("assistant/delta", runId, 2, { text: "before crash" }, false),
    ];
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      if (request.method === "runtime/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { runs: [{ sessionId: "session-reattached", runId, lifecycle: "RUNNING" }] },
        });
      } else if (request.method === "runtime/snapshot") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            lifecycle: "RUNNING",
            sessionId: "session-reattached",
            runId,
            snapshotSequence: 2,
            cursor: 0,
            events: snapshotEvents,
            nextCursor: -1,
            totalEvents: 2,
            complete: true,
          },
        });
      } else if (request.method === "run/cancel") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true, reason: "accepted" },
        });
      } else {
        throw new Error(`Unexpected fixture request ${String(request.method)}`);
      }
    });
    const client = new LongoAppClient(transport, { clientVersion: "typescript-test" });
    client.resumeInitialization(structuredClone(authoritative));
    const observed: AppEvent[] = [];
    client.onEvent((value) => observed.push(value));
    transport.send(event("tool/started", runId, 3, { toolName: "read_file" }, false));

    const snapshots = await client.reattachRuntime();
    expect(snapshots[0]?.snapshotSequence).toBe(2);
    expect(observed.map((value) => value.sequence)).toEqual([1, 2, 3]);
    expect(await client.cancelRun({ runId, reason: "test" })).toEqual({
      accepted: true,
      reason: "accepted",
    });
    expect(methods).toEqual(["runtime/list", "runtime/snapshot", "run/cancel"]);
    await client.close();
  });

  test("reattaches concurrent Runs and joins each buffered event at its own watermark", async () => {
    const firstTransport = new MemoryTransport(async (request) => {
      if (request.method !== "initialize") throw new Error("Unexpected fixture request");
      respondInitialize(firstTransport, request);
    });
    const first = new LongoAppClient(firstTransport, { clientVersion: "typescript-test" });
    const authoritative = (await first.initialize()).result;
    await first.close();

    const runs = [
      { sessionId: "session-parallel-a", runId: "run-parallel-a" },
      { sessionId: "session-parallel-b", runId: "run-parallel-b" },
    ] as const;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "runtime/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { runs: runs.map((run) => ({ ...run, lifecycle: "RUNNING" })) },
        });
        return;
      }
      if (request.method === "runtime/snapshot") {
        const runId = String((request.params as Record<string, unknown>).runId);
        const run = runs.find((candidate) => candidate.runId === runId);
        if (run === undefined) throw new Error("Unexpected fixture Run");
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            lifecycle: "RUNNING",
            sessionId: run.sessionId,
            runId,
            snapshotSequence: 1,
            cursor: 0,
            events: [eventParams("run/started", runId, 1, { state: "RUNNING" }, false)],
            nextCursor: -1,
            totalEvents: 1,
            complete: true,
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture request ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, { clientVersion: "typescript-test" });
    client.resumeInitialization(structuredClone(authoritative));
    const observed: AppEvent[] = [];
    client.onEvent((value) => observed.push(value));
    transport.send(event("assistant/delta", runs[0].runId, 2, { text: "A live" }, false));
    transport.send(event("assistant/delta", runs[1].runId, 2, { text: "B live" }, false));

    const snapshots = await client.reattachRuntime();

    expect(snapshots.map((snapshot) => snapshot.runId)).toEqual(runs.map((run) => run.runId));
    expect(observed.map((value) => `${value.runId}:${value.sequence}`)).toEqual([
      "run-parallel-a:1",
      "run-parallel-b:1",
      "run-parallel-a:2",
      "run-parallel-b:2",
    ]);
    await client.close();
  });

  test("isolates unavailable Run history and accepts only the independent terminal identity", async () => {
    const firstTransport = new MemoryTransport(async (request) => {
      if (request.method !== "initialize") throw new Error("Unexpected fixture request");
      respondInitialize(firstTransport, request);
    });
    const first = new LongoAppClient(firstTransport, { clientVersion: "typescript-test" });
    const authoritative = (await first.initialize()).result;
    await first.close();

    const transport = new MemoryTransport(async (request) => {
      if (request.method === "runtime/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runs: [
              { sessionId: "session-incomplete", runId: "run-incomplete", lifecycle: "RUNNING" },
              { sessionId: "old", runId: "finished", lifecycle: "TERMINAL" },
              { sessionId: "other", runId: "normal", lifecycle: "RUNNING" },
            ],
          },
        });
        return;
      }
      const target = (request.params as { runId: string }).runId;
      if (target === "normal" || target === "finished") {
        const normal = target === "normal";
        const sessionId = normal ? "other" : "old";
        const snapshotSequence = normal ? 1 : 80;
        const retained = eventParams(normal ? "run/started" : "run/completed", target, snapshotSequence,
          normal ? { state: "RUNNING" } : { finalTextChunks: 2 }, !normal);
        transport.send({ jsonrpc: "2.0", id: request.id, result: {
          lifecycle: normal ? "RUNNING" : "TERMINAL", sessionId, runId: target, snapshotSequence, cursor: 0,
          events: [{ ...retained, sessionId }], nextCursor: -1, totalEvents: 1, complete: normal,
        } });
        return;
      }
      if (request.method !== "runtime/snapshot") {
        throw new Error(`Unexpected fixture request ${String(request.method)}`);
      }
      transport.send({
        jsonrpc: "2.0",
        id: request.id,
        result: {
          lifecycle: "RUNNING",
          sessionId: "session-incomplete",
          runId: "run-incomplete",
          snapshotSequence: 4,
          cursor: 0,
          events: [],
          nextCursor: -1,
          totalEvents: 0,
          complete: false,
        },
      });
    });
    const client = new LongoAppClient(transport, { clientVersion: "typescript-test" });
    client.resumeInitialization(structuredClone(authoritative));
    const observed: AppEvent[] = [];
    client.onEvent((event) => observed.push(event));
    const snapshots = await client.reattachRuntime();
    expect(snapshots.map((page) => page.complete)).toEqual([false, false, true]);
    expect(client.runningWithoutHistory("run-incomplete")).toBeTrue();
    expect(client.runningWithoutHistory("finished")).toBeFalse();
    expect(await client.waitForTerminal("finished")).toMatchObject({ historyComplete: false });
    expect(observed.map((event) => event.runId)).toEqual(["finished", "normal"]);
    await expect(client.steer({ runId: "run-incomplete", inputId: "blocked", prompt: plainPromptSubmission("stop") }))
      .rejects.toMatchObject({ reasonCode: "client.runtime-snapshot-incomplete" });
    const settled = event("run/failed", "run-incomplete", 5, {}, true);
    transport.send({ ...settled, params: { ...(settled.params as object), sessionId: "session-incomplete" } });
    expect(await client.waitForTerminal("run-incomplete")).toMatchObject({ historyComplete: false });
    expect(client.runningWithoutHistory("run-incomplete")).toBeFalse();
    await client.close();
  });

  test("validates Host-persisted preferences and structured drafts", async () => {
    const preferences = {
      theme: "DARK" as const,
      locale: "zh-CN",
      notifyWhenUnfocused: true,
      sessionWidth: 260,
      reviewWidth: 460,
      lastDetailTab: "DIFF" as const,
      transcriptMode: "NORMAL" as const,
    };
    const draft = {
      version: 1,
      parts: [
        {
          kind: "TEXT" as const,
          text: "修复 ",
          referenceType: "",
          referenceId: "",
          referenceLabel: "",
          attributes: {},
        },
        {
          kind: "REFERENCE" as const,
          text: "",
          referenceType: "file",
          referenceId: "ref-1",
          referenceLabel: "OrderService.java",
          attributes: { path: "src/OrderService.java" },
        },
      ],
      attachments: [],
      metadata: { source: "composer" },
    };
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      const id = String(request.id);
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "product/state/read") {
        transport.send({
          jsonrpc: "2.0",
          id,
          result: {
            revision: 0,
            sessionId: "session-state",
            preferences,
            draft,
          },
        });
      } else if (request.method === "product/state/update") {
        transport.send({
          jsonrpc: "2.0",
          id,
          result: {
            applied: true,
            state: {
              revision: 1,
              sessionId: "session-state",
              preferences,
              draft,
            },
          },
        });
      }
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "product-state-test",
    });
    await client.initialize();
    const restored = await client.readProductState({
      sessionId: "session-state",
    });
    expect(restored.draft).toEqual(draft);
    const written = await client.updateProductState({
      expectedRevision: restored.revision,
      sessionId: restored.sessionId,
      preferences,
      draft,
    });
    expect(written.applied).toBe(true);
    expect(written.state.revision).toBe(1);
    expect(methods).toEqual([
      "initialize",
      "product/state/read",
      "product/state/update",
    ]);
    await client.close();
  });

  test.each([
    ["ordinary", "session-brief"],
    ["internal line feed", "session\nbrief"],
    ["internal tab", "session\tbrief"],
    ["non-breaking space boundary", "\u00a0session-brief\u00a0"],
    ["unpaired high surrogate", "session-\ud800"],
    ["unpaired low surrogate", "session-\udc00"],
    ["maximum identity", "s".repeat(160)],
  ] as const)("validates Java-authoritative task briefs for %s", async (_label, sessionId) => {
    const current = {
      sessionId,
      revision: 2,
      objective: "Preserve retry context",
      successCriteria: [{
        id: "criterion:context",
        text: "Context survives every retry",
        evidenceBinding: "CURRENT_VERIFICATION",
      }],
      constraints: [{
        id: "constraint:api",
        text: "Keep the public API stable",
        evidenceBinding: "NONE",
      }],
      updatedAt: "2026-08-22T10:00:00Z",
    } as const;
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      const id = String(request.id);
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "task/brief/read") {
        expect(request.params).toEqual({ sessionId });
        transport.send({ jsonrpc: "2.0", id, result: current });
      } else if (request.method === "task/brief/update") {
        expect(request.params).toMatchObject({ sessionId, expectedRevision: current.revision });
        transport.send({
          jsonrpc: "2.0",
          id,
          result: {
            applied: true,
            brief: { ...current, revision: 3, objective: "Prove retry context is preserved" },
          },
        });
      }
    });
    const client = new LongoAppClient(transport, { clientVersion: "task-brief-test" });
    await client.initialize();
    const restored = await client.readTaskBrief({ sessionId: current.sessionId });
    expect(restored.sessionId).toBe(sessionId);
    const updated = await client.updateTaskBrief({
      sessionId: current.sessionId,
      expectedRevision: restored.revision,
      objective: "Prove retry context is preserved",
      successCriteria: restored.successCriteria,
      constraints: restored.constraints,
    });
    expect(updated).toMatchObject({ applied: true, brief: { sessionId, revision: 3 } });
    expect(methods).toEqual(["initialize", "task/brief/read", "task/brief/update"]);
    await client.close();
  });

  test.each([
    "2026-02-30T01:00:00Z",
    "2026-09-07 01:00:00Z",
    "2026-09-07T24:00:00Z",
  ])("rejects an invalid task-brief UTC instant: %s", async (updatedAt) => {
    const sessionId = "session-brief-time";
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") respondInitialize(transport, request);
      else transport.send({ jsonrpc: "2.0", id: request.id, result: {
        sessionId, revision: 1, objective: "Review date evidence",
        successCriteria: [], constraints: [], updatedAt,
      } });
    });
    const client = new LongoAppClient(transport, { clientVersion: "brief-time-test" });
    await client.initialize();
    try {
      await expect(client.readTaskBrief({ sessionId }))
        .rejects.toMatchObject({ reasonCode: "client.result-invalid" });
    } finally {
      await client.close();
    }
  });

  test.each([
    "2026-02-30T01:00:00Z",
    "2026-09-07 01:00:00Z",
    "2026-09-07T24:00:00Z",
  ])("rejects an invalid live-event UTC instant: %s", async (occurredAt) => {
    const runId = "run-time-test";
    const inputId = "input-time-test";
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") respondInitialize(transport, request);
      else if (request.method === "run/start") {
        transport.send({ jsonrpc: "2.0", id: request.id,
          result: { runId, inputId, outcome: "STARTED" } });
      } else if (request.method === "run/cancel") {
        transport.send({ jsonrpc: "2.0", method: "run/event", params: {
          ...eventParams("run/started", runId, 1, { state: "RUNNING" }, false),
          occurredAt,
        } });
        transport.send({ jsonrpc: "2.0", id: request.id,
          result: { accepted: true, reason: "accepted" } });
      }
    });
    const client = new LongoAppClient(transport, { clientVersion: "event-time-test" });
    await client.initialize();
    await client.startRun({
      prompt: plainPromptSubmission("Review date evidence"), inputId, sessionId: "",
      intent: "NORMAL", approvalPolicy: "REQUEST_APPROVAL", metadata: {},
    });
    try {
      await expect(client.cancelRun({ runId, reason: "Validate live event evidence" }))
        .rejects.toMatchObject({ reasonCode: "client.event-invalid" });
    } finally {
      await client.close();
    }
  });

  test("rejects noncanonical or oversized task-brief Session identities before sending", async () => {
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      if (request.method === "initialize") respondInitialize(transport, request);
    });
    const client = new LongoAppClient(transport, { clientVersion: "task-brief-boundary-test" });
    await client.initialize();
    try {
      for (const sessionId of ["", " ", " session", "session ", "\0session", "session\0", "s".repeat(161)]) {
        expect(() => client.readTaskBrief({ sessionId })).toThrow();
        expect(() => client.updateTaskBrief({
          sessionId,
          expectedRevision: 0,
          objective: "Preserve the original identity",
          successCriteria: [],
          constraints: [],
        })).toThrow();
      }
      expect(methods).toEqual(["initialize"]);
    } finally {
      await client.close();
    }
  });

  test("previews, commits, and reconciles one Product-owned Git handoff", async () => {
    const operationId = "123e4567-e89b-42d3-a456-426614174000";
    const sessionId = "session-delivery";
    const runId = "run-delivery";
    const headOid = "a".repeat(40);
    const treeOid = "b".repeat(40);
    const commitOid = "c".repeat(40);
    const previewDigest = "d".repeat(64);
    const receipt = {
      operationId,
      sessionId,
      runId,
      commitOid,
      parentOid: headOid,
      treeOid,
      branch: "main",
      message: "Fix retry settlement",
      committedAt: "2026-08-22T12:00:00Z",
    } as const;
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      const id = String(request.id);
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "delivery/git/preview") {
        transport.send({
          jsonrpc: "2.0",
          id,
          result: {
            ...localDeliveryTarget(false),
            outcome: "READY",
            sessionId,
            runId,
            branch: "main",
            headOid,
            treeOid,
            previewDigest,
            suggestedMessage: receipt.message,
            verificationKind: "TEST",
            files: [{ path: "src/Retry.java", status: "MODIFIED", additions: 4, deletions: 1 }],
            receipt: [],
            reasonCode: "",
            explanation: "",
          },
        });
      } else if (request.method === "delivery/git/commit") {
        transport.send({
          jsonrpc: "2.0",
          id,
          result: {
            ...localDeliveryTarget(true),
            outcome: "COMMITTED",
            operationId,
            sessionId,
            runId,
            currentHeadOid: commitOid,
            receipt: [receipt],
            reasonCode: "",
            explanation: "",
          },
        });
      } else if (request.method === "delivery/git/reconcile") {
        transport.send({
          jsonrpc: "2.0",
          id,
          result: {
            ...localDeliveryTarget(true),
            outcome: "ALREADY_COMMITTED",
            operationId,
            sessionId,
            runId,
            currentHeadOid: commitOid,
            receipt: [receipt],
            reasonCode: "",
            explanation: "",
          },
        });
      }
    });
    const client = new LongoAppClient(transport, { clientVersion: "git-delivery-test" });
    await client.initialize();
    const preview = await client.previewGitDelivery({ sessionId, runId });
    const params = {
      operationId,
      sessionId,
      runId,
      expectedHeadOid: preview.headOid,
      expectedTreeOid: preview.treeOid,
      previewDigest: preview.previewDigest,
      message: preview.suggestedMessage,
    } as const;
    expect((await client.commitGitDelivery(params)).outcome).toBe("COMMITTED");
    expect((await client.reconcileGitDelivery(params)).receipt[0]?.commitOid).toBe(commitOid);
    expect(methods).toEqual([
      "initialize",
      "delivery/git/preview",
      "delivery/git/commit",
      "delivery/git/reconcile",
    ]);
    await client.close();
  });

  test("transports an empty preview digest for an exact retained Git receipt", async () => {
    const receipt = {
      operationId: "123e4567-e89b-42d3-a456-426614174000",
      sessionId: "session-retained-delivery",
      runId: "run-retained-delivery",
      commitOid: "c".repeat(40),
      parentOid: "a".repeat(40),
      treeOid: "b".repeat(40),
      branch: "main",
      message: "Fix retry settlement",
      committedAt: "2026-08-22T12:00:00Z",
    } as const;
    const params = {
      operationId: receipt.operationId,
      sessionId: receipt.sessionId,
      runId: receipt.runId,
      expectedHeadOid: receipt.parentOid,
      expectedTreeOid: receipt.treeOid,
      previewDigest: "",
      message: receipt.message,
    } as const;
    const methods: string[] = [];
    const intents: unknown[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "delivery/git/commit" || request.method === "delivery/git/reconcile") {
        intents.push(request.params);
        transport.send({
          jsonrpc: "2.0",
          id: String(request.id),
          result: {
            ...localDeliveryTarget(true),
            outcome: "ALREADY_COMMITTED",
            operationId: receipt.operationId,
            sessionId: receipt.sessionId,
            runId: receipt.runId,
            currentHeadOid: receipt.commitOid,
            receipt: [receipt],
            reasonCode: "",
            explanation: "",
          },
        });
      }
    });
    const client = new LongoAppClient(transport, { clientVersion: "retained-git-receipt-test" });
    await client.initialize();

    expect((await client.commitGitDelivery(params)).receipt).toEqual([receipt]);
    expect((await client.reconcileGitDelivery(params)).receipt).toEqual([receipt]);
    expect(methods).toEqual(["initialize", "delivery/git/commit", "delivery/git/reconcile"]);
    expect(intents).toEqual([params, params]);
    await client.close();
  });

  for (const method of ["commit", "reconcile"] as const) {
    for (const scenario of [
      { outcome: "ALREADY_COMMITTED", originalReceipt: true, headObserved: true, accepted: true },
      ...(["parentOid", "treeOid", "message"] as const).map((mismatch) => ({
        outcome: "COMMITTED", originalReceipt: false, headObserved: true, accepted: false, mismatch,
      })),
      { outcome: "COMMITTED", originalReceipt: false, headObserved: true, accepted: true },
      { outcome: "COMMITTED", originalReceipt: true, headObserved: true, accepted: false },
      { outcome: "ALREADY_COMMITTED", originalReceipt: true, headObserved: false, accepted: true },
      { outcome: "COMMITTED", originalReceipt: false, headObserved: false, accepted: true },
      { outcome: "COMMITTED", originalReceipt: true, headObserved: false, accepted: false },
    ] as const) {
      test(`keeps Git receipt occurrence identity for ${method}: ${scenario.outcome}, original=${scenario.originalReceipt}, head=${scenario.headObserved}, mismatch=${"mismatch" in scenario ? scenario.mismatch : "none"}`, async () => {
        const operationId = "123e4567-e89b-42d3-a456-426614174000";
        const originalOperationId = "123e4567-e89b-42d3-a456-426614174001";
        const sessionId = "session-receipt-identity";
        const runId = "run-receipt-identity";
        const commitOid = "c".repeat(40);
        const params = {
          operationId,
          sessionId,
          runId,
          expectedHeadOid: "a".repeat(40),
          expectedTreeOid: "b".repeat(40),
          previewDigest: "d".repeat(64),
          message: "Preserve the original occurrence",
        };
        const receipt = {
          operationId: scenario.originalReceipt ? originalOperationId : operationId,
          sessionId,
          runId,
          commitOid,
          parentOid: params.expectedHeadOid,
          treeOid: params.expectedTreeOid,
          branch: "main",
          message: params.message,
          committedAt: "2026-10-25T01:00:00.123456789Z",
          ...("mismatch" in scenario ? { [scenario.mismatch]: "e".repeat(40) } : {}),
        };
        const transport = new MemoryTransport(async (request) => {
          if (request.method === "initialize") {
            respondInitialize(transport, request);
          } else if (request.method === `delivery/git/${method}`) {
            transport.send({
              jsonrpc: "2.0",
              id: request.id,
              result: {
                ...localDeliveryTarget(true),
                outcome: scenario.outcome,
                operationId,
                sessionId,
                runId,
                currentHeadOid: scenario.headObserved ? commitOid : "",
                receipt: [receipt],
                reasonCode: "",
                explanation: "",
              },
            });
          } else {
            throw new Error(`Unexpected fixture method: ${String(request.method)}`);
          }
        });
        const client = new LongoAppClient(transport, { clientVersion: "receipt-identity-test" });
        try {
          await client.initialize();
          const result = method === "commit"
            ? client.commitGitDelivery(params)
            : client.reconcileGitDelivery(params);
          if (scenario.accepted) {
            expect((await result).receipt[0]).toEqual(receipt);
          } else {
            await expect(result).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
          }
        } finally {
          await client.close();
        }
      });
    }
  }

  for (const answerOriginal of [true, false]) {
    test(`settles Git replies against the sent request snapshot: original=${answerOriginal}`, async () => {
      const params = {
        operationId: "123e4567-e89b-42d3-a456-426614174021",
        sessionId: "session-sent",
        runId: "run-sent",
        expectedHeadOid: "a".repeat(40),
        expectedTreeOid: "b".repeat(40),
        previewDigest: "d".repeat(64),
        message: "Commit the sent request",
      };
      const original = { ...params };
      let sent: unknown;
      const commitOid = "c".repeat(40);
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") {
          respondInitialize(transport, request);
          return;
        }
        if (request.method !== "delivery/git/commit") throw new Error("Unexpected fixture method");
        sent = request.params;
        const identity = answerOriginal ? original : params;
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            ...localDeliveryTarget(true),
            outcome: "COMMITTED",
            operationId: identity.operationId,
            sessionId: identity.sessionId,
            runId: identity.runId,
            currentHeadOid: commitOid,
            receipt: [{
              operationId: identity.operationId,
              sessionId: identity.sessionId,
              runId: identity.runId,
              commitOid,
              parentOid: identity.expectedHeadOid,
              treeOid: identity.expectedTreeOid,
              branch: "main",
              message: identity.message,
              committedAt: "2026-10-25T08:00:00Z",
            }],
            reasonCode: "",
            explanation: "",
          },
        });
      });
      const client = new LongoAppClient(transport, { clientVersion: "sent-request-snapshot" });
      try {
        await client.initialize();
        const pending = client.commitGitDelivery(params);
        params.operationId = "123e4567-e89b-42d3-a456-426614174022";
        params.sessionId = "session-not-sent";
        params.message = "This mutation was never sent";
        if (answerOriginal) {
          expect((await pending).receipt[0]?.operationId).toBe(original.operationId);
        } else {
          await expect(pending).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
        }
        expect(sent).toEqual(original);
      } finally {
        await client.close();
      }
    });
  }

  test("previews, pushes, and reconciles one exact remote Git delivery", async () => {
    const operationId = "123e4567-e89b-42d3-a456-426614174009";
    const sessionId = "session-push";
    const runId = "run-push";
    const localOid = "e".repeat(40);
    const remoteOid = "d".repeat(40);
    const previewDigest = "f".repeat(64);
    const receipt = {
      sessionId,
      runId,
      remote: "origin",
      remoteLocation: "https://github.com/example/project.git",
      branch: "feature/retry-fix",
      remoteRef: "refs/heads/feature/retry-fix",
      commitOid: localOid,
      previousRemoteOid: remoteOid,
      observedAt: "2026-09-22T03:00:00Z",
    } as const;
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      const id = String(request.id);
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "delivery/git/push/preview") {
        transport.send({ jsonrpc: "2.0", id, result: {
          outcome: "READY", sessionId, runId, remote: receipt.remote, remoteLocation: receipt.remoteLocation,
          branch: receipt.branch,
          remoteRef: receipt.remoteRef, localOid, remoteOid, previewDigest, receipt: [],
          reasonCode: "", explanation: "",
        } });
      } else if (request.method === "delivery/git/push") {
        transport.send({ jsonrpc: "2.0", id, result: {
          outcome: "PUSHED", operationId, sessionId, runId, currentRemoteOid: localOid,
          receipt: [receipt], reasonCode: "", explanation: "",
        } });
      } else if (request.method === "delivery/git/push/reconcile") {
        transport.send({ jsonrpc: "2.0", id, result: {
          outcome: "ALREADY_PUSHED", operationId, sessionId, runId, currentRemoteOid: localOid,
          receipt: [receipt], reasonCode: "", explanation: "",
        } });
      }
    });
    const client = new LongoAppClient(transport, { clientVersion: "git-push-test" });
    await client.initialize();
    const preview = await client.previewGitPush({ sessionId, runId });
    const params = {
      operationId,
      sessionId,
      runId,
      remote: preview.remote,
      remoteLocation: preview.remoteLocation,
      branch: preview.branch,
      remoteRef: preview.remoteRef,
      expectedLocalOid: preview.localOid,
      expectedRemoteOid: preview.remoteOid,
      previewDigest: preview.previewDigest,
    } as const;
    expect((await client.pushGitDelivery(params)).outcome).toBe("PUSHED");
    expect((await client.reconcileGitPush(params)).receipt[0]?.commitOid).toBe(localOid);
    expect(methods).toEqual(["initialize", "delivery/git/push/preview", "delivery/git/push",
      "delivery/git/push/reconcile"]);
    await client.close();
  });

  test("previews, creates, and reconciles one exact hosted pull request", async () => {
    const operationId = "123e4567-e89b-42d3-a456-426614174010";
    const sessionId = "session-pr";
    const runId = "run-pr";
    const commitOid = "a".repeat(40);
    const previewDigest = "b".repeat(64);
    const receipt = {
      number: 41,
      url: "https://github.com/example/project/pull/41",
      host: "github.com",
      repository: "example/project",
      baseBranch: "main",
      headBranch: "feature/retry-fix",
      commitOid,
      title: "Fix retry propagation",
      draft: true,
      state: "OPEN",
      observedAt: "2026-09-22T03:10:00Z",
    } as const;
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      const id = String(request.id);
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "delivery/git/pull-request/preview") {
        transport.send({ jsonrpc: "2.0", id, result: {
          outcome: "READY", sessionId, runId, host: receipt.host, repository: receipt.repository,
          baseBranch: receipt.baseBranch, headBranch: receipt.headBranch, commitOid,
          previousRequestNumber: 0, suggestedTitle: receipt.title,
          suggestedBody: "## Summary\n\nFix retry propagation\n", previewDigest,
          receipt: [], reasonCode: "", explanation: "",
        } });
      } else if (request.method === "delivery/git/pull-request/create") {
        transport.send({ jsonrpc: "2.0", id, result: {
          outcome: "CREATED", operationId, sessionId, runId, receipt: [receipt], reasonCode: "", explanation: "",
        } });
      } else if (request.method === "delivery/git/pull-request/reconcile") {
        transport.send({ jsonrpc: "2.0", id, result: {
          outcome: "ALREADY_CREATED", operationId, sessionId, runId, receipt: [receipt],
          reasonCode: "", explanation: "",
        } });
      }
    });
    const client = new LongoAppClient(transport, { clientVersion: "git-pull-request-test" });
    await client.initialize();
    const preview = await client.previewGitPullRequest({ sessionId, runId });
    const params = {
      operationId,
      sessionId,
      runId,
      host: preview.host,
      repository: preview.repository,
      baseBranch: preview.baseBranch,
      headBranch: preview.headBranch,
      expectedCommitOid: preview.commitOid,
      expectedPreviousRequestNumber: preview.previousRequestNumber,
      title: preview.suggestedTitle,
      body: preview.suggestedBody,
      draft: true,
      previewDigest: preview.previewDigest,
    } as const;
    expect((await client.createGitPullRequest(params)).outcome).toBe("CREATED");
    expect((await client.reconcileGitPullRequest(params)).receipt[0]?.number).toBe(41);
    expect(methods).toEqual(["initialize", "delivery/git/pull-request/preview",
      "delivery/git/pull-request/create", "delivery/git/pull-request/reconcile"]);
    await client.close();
  });

  test("previews, applies, and reconciles one Product-owned workspace restoration", async () => {
    const operationId = "123e4567-e89b-42d3-a456-426614174001";
    const sessionId = "session-revert";
    const runId = "run-revert";
    const previewDigest = "e".repeat(64);
    const receipt = {
      operationId,
      sessionId,
      runId,
      fileCount: 1,
      revertedAt: "2026-08-28T00:00:00Z",
    } as const;
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      const id = String(request.id);
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "workspace/revert/preview") {
        transport.send({ jsonrpc: "2.0", id, result: {
          outcome: "READY", sessionId, runId, previewDigest,
          files: [{ path: "src/Retry.java", status: "MODIFIED" }],
          operation: [], receipt: [], reasonCode: "", explanation: "",
        } });
      } else if (request.method === "workspace/revert/apply") {
        transport.send({ jsonrpc: "2.0", id, result: {
          outcome: "REVERTED", operationId, sessionId, runId,
          receipt: [receipt], reasonCode: "", explanation: "",
        } });
      } else if (request.method === "workspace/revert/reconcile") {
        transport.send({ jsonrpc: "2.0", id, result: {
          outcome: "ALREADY_REVERTED", operationId, sessionId, runId,
          receipt: [receipt], reasonCode: "", explanation: "",
        } });
      }
    });
    const client = new LongoAppClient(transport, { clientVersion: "workspace-revert-test" });
    await client.initialize();
    const preview = await client.previewWorkspaceRevert({ sessionId, runId });
    const params = { operationId, sessionId, runId, previewDigest: preview.previewDigest } as const;
    expect((await client.applyWorkspaceRevert(params)).outcome).toBe("REVERTED");
    expect((await client.reconcileWorkspaceRevert(params)).receipt[0]?.fileCount).toBe(1);
    expect(methods).toEqual([
      "initialize",
      "workspace/revert/preview",
      "workspace/revert/apply",
      "workspace/revert/reconcile",
    ]);
    await client.close();
  });


  test.each(["fresh", "retained", "recovery", "reverted", "unavailable"] as const)(
    "accepts the exact %s workspace restoration preview through the wire client",
    async (kind) => {
      const params = { operationId: "123e4567-e89b-42d3-a456-426614174001",
        sessionId: "session-revert", runId: "run-revert", previewDigest: "e".repeat(64) };
      const ready = kind === "fresh" || kind === "retained";
      const preview: WorkspaceRevertPreviewResult = {
        outcome: ready ? "READY" : kind === "recovery" ? "RECOVERY_REQUIRED"
          : kind === "reverted" ? "ALREADY_REVERTED" : "UNAVAILABLE",
        sessionId: params.sessionId, runId: params.runId,
        previewDigest: ready || kind === "recovery" ? params.previewDigest : "",
        files: ready ? [{ path: "src/Retry.java", status: "MODIFIED" }] : [],
        operation: kind === "retained" || kind === "recovery" ? [params] : [],
        receipt: kind === "reverted" ? [{ operationId: params.operationId,
          sessionId: params.sessionId, runId: params.runId, fileCount: 1,
          revertedAt: "2026-11-18T00:00:00Z" }] : [],
        reasonCode: kind === "recovery" || kind === "unavailable" ? "revert.needs-attention" : "",
        explanation: kind === "recovery" || kind === "unavailable" ? "Original workspace state requires attention." : "",
      };
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") respondInitialize(transport, request);
        else transport.send({ jsonrpc: "2.0", id: request.id, result: preview });
      });
      const client = new LongoAppClient(transport, { clientVersion: "workspace-revert-preview" });
      try {
        await client.initialize();
        expect(await client.previewWorkspaceRevert({ sessionId: params.sessionId, runId: params.runId })).toEqual(preview);
      } finally { await client.close(); }
    },
  );

  test.each([
    "missing operation", "duplicate operation", "foreign session", "foreign run", "foreign digest",
    "invalid operation id", "extra operation field", "recovery without operation", "recovery with files",
    "recovery without reason", "recovery without explanation", "unavailable with operation",
    "reverted with operation", "duplicate file", "reverted with digest", "reverted with files",
    "reverted with reason", "reverted with explanation",
  ] as const)("rejects %s in workspace restoration previews", async (fault) => {
    const params = { operationId: "123e4567-e89b-42d3-a456-426614174001",
      sessionId: "session-revert", runId: "run-revert", previewDigest: "e".repeat(64) };
    const preview: Record<string, unknown> = {
      outcome: "READY", sessionId: params.sessionId, runId: params.runId,
      previewDigest: params.previewDigest, files: [{ path: "src/Retry.java", status: "MODIFIED" }],
      operation: [params], receipt: [], reasonCode: "", explanation: "",
    };
    switch (fault) {
      case "missing operation": delete preview.operation; break;
      case "duplicate operation": preview.operation = [params, params]; break;
      case "foreign session": preview.operation = [{ ...params, sessionId: "another-session" }]; break;
      case "foreign run": preview.operation = [{ ...params, runId: "another-run" }]; break;
      case "foreign digest": preview.operation = [{ ...params, previewDigest: "f".repeat(64) }]; break;
      case "invalid operation id": preview.operation = [{ ...params, operationId: "not-a-uuid" }]; break;
      case "extra operation field": preview.operation = [{ ...params, retry: true }]; break;
      case "duplicate file":
        preview.files = [{ path: "src/Retry.java", status: "MODIFIED" }, { path: "src/Retry.java", status: "MODIFIED" }];
        break;
      case "recovery without operation":
      case "recovery with files":
      case "recovery without reason":
      case "recovery without explanation":
        Object.assign(preview, { outcome: "RECOVERY_REQUIRED", files: [],
          reasonCode: "revert.recovery-required", explanation: "Reconcile the original operation." });
        if (fault === "recovery without operation") preview.operation = [];
        if (fault === "recovery with files") preview.files = [{ path: "src/Retry.java", status: "MODIFIED" }];
        if (fault === "recovery without reason") preview.reasonCode = "";
        if (fault === "recovery without explanation") preview.explanation = "";
        break;
      case "unavailable with operation":
        Object.assign(preview, { outcome: "UNAVAILABLE", previewDigest: "", files: [],
          reasonCode: "revert.unavailable", explanation: "No safe restoration preview." });
        break;
      case "reverted with operation":
      case "reverted with digest":
      case "reverted with files":
      case "reverted with reason":
      case "reverted with explanation":
        Object.assign(preview, { outcome: "ALREADY_REVERTED", previewDigest: "", files: [],
          operation: fault === "reverted with operation" ? [params] : [],
          receipt: [{ operationId: params.operationId, sessionId: params.sessionId, runId: params.runId,
            fileCount: 1, revertedAt: "2026-11-18T00:00:00Z" }] });
        if (fault === "reverted with digest") preview.previewDigest = params.previewDigest;
        if (fault === "reverted with files") preview.files = [{ path: "src/Retry.java", status: "MODIFIED" }];
        if (fault === "reverted with reason") preview.reasonCode = "revert.unavailable";
        if (fault === "reverted with explanation") preview.explanation = "Unverified extra facts.";
        break;
    }
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") respondInitialize(transport, request);
      else transport.send({ jsonrpc: "2.0", id: request.id, result: preview });
    });
    const client = new LongoAppClient(transport, { clientVersion: "workspace-revert-preview-invalid" });
    try {
      await client.initialize();
      await expect(client.previewWorkspaceRevert({ sessionId: params.sessionId, runId: params.runId }))
        .rejects.toMatchObject({ reasonCode: "client.result-invalid" });
    } finally { await client.close(); }
  });


  test.each(["REVERTED", "ALREADY_REVERTED"] as const)(
    "rejects a foreign operation receipt for %s workspace restoration",
    async (outcome) => {
      const params = { operationId: "123e4567-e89b-42d3-a456-426614174001",
        sessionId: "session-revert", runId: "run-revert", previewDigest: "e".repeat(64) };
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") respondInitialize(transport, request);
        else transport.send({ jsonrpc: "2.0", id: request.id, result: {
          outcome, operationId: params.operationId, sessionId: params.sessionId, runId: params.runId,
          receipt: [{ operationId: "123e4567-e89b-42d3-a456-426614174099",
            sessionId: params.sessionId, runId: params.runId, fileCount: 1,
            revertedAt: "2026-11-18T00:00:00Z" }], reasonCode: "", explanation: "",
        } });
      });
      const client = new LongoAppClient(transport, { clientVersion: "workspace-revert-receipt-invalid" });
      try {
        await client.initialize();
        const response = outcome === "REVERTED" ? client.applyWorkspaceRevert(params)
          : client.reconcileWorkspaceRevert(params);
        await expect(response).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
      } finally { await client.close(); }
    },
  );

  test("stages, reads, and deletes integrity-bound Product artifacts", async () => {
    const identity = "a".repeat(32);
    const uri = `product-artifact://${identity}`;
    const uploadId = `product-upload:${"b".repeat(32)}`;
    const digest = sha256("hi");
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      const id = String(request.id);
      switch (request.method) {
        case "initialize":
          respondInitialize(transport, request);
          break;
        case "product/artifact/stage":
          transport.send({
            jsonrpc: "2.0",
            id,
            result: {
              uploadId,
              receivedBytes: 2,
              complete: true,
              artifactId: `product-artifact:${identity}`,
              artifactUri: uri,
              expiresAt: "2026-08-16T12:00:00Z",
              preview: "hi",
            },
          });
          break;
        case "product/artifact/read":
          transport.send({
            jsonrpc: "2.0",
            id,
            result: {
              uri,
              sha256: digest,
              totalBytes: 2,
              offset: 0,
              data: "aGk=",
              endOfArtifact: true,
              expiresAt: "2026-08-16T12:00:00Z",
            },
          });
          break;
        case "product/artifact/delete":
          transport.send({
            jsonrpc: "2.0",
            id,
            result: { uri, deleted: true },
          });
          break;
      }
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "product-artifact-test",
    });
    await client.initialize();
    const staged = await client.stageProductArtifact({
      uploadId: "",
      kind: "pasted-text",
      scope: "DRAFT",
      sessionId: "",
      label: "Pasted text · 2 bytes",
      mediaType: "text/plain",
      totalBytes: 2,
      sha256: digest,
      offset: 0,
      data: "aGk=",
    });
    expect(staged.artifactUri).toBe(uri);
    expect(() => client.stageProductArtifact({
      uploadId: "",
      kind: "pasted-text",
      scope: "DRAFT",
      sessionId: "",
      label: "non-canonical",
      mediaType: "text/plain",
      totalBytes: 1,
      sha256: sha256("f"),
      offset: 0,
      data: "Zh==",
    })).toThrow(expect.objectContaining({
      reasonCode: "client.params-invalid",
    }));
    const page = await client.readProductArtifact({
      uri,
      offset: 0,
      maxBytes: 2,
    });
    expect(page).toMatchObject({ sha256: digest, data: "aGk=" });
    expect(await client.deleteProductArtifact({ uri })).toEqual({
      uri,
      deleted: true,
    });
    expect(methods).toEqual([
      "initialize",
      "product/artifact/stage",
      "product/artifact/read",
      "product/artifact/delete",
    ]);
    await client.close();
  });

  test("correlates requests and validates approval plus lossless task final", async () => {
    const finalText = "done 😀";
    const digest = sha256(finalText);
    const providerCallEvidence = {
      call: 1,
      modelId: "fixture-model",
      runId: "run_fixture",
      turnId: "turn_fixture",
      purpose: "task",
      outcome: "SETTLED",
      terminationKind: "COMPLETED",
      failureCode: "",
      emittedEvent: true,
      providerResponseObserved: true,
      cancellationRequested: false,
      normalized: true,
      inputTokens: "12",
      cacheReadInputTokens: "9",
      cacheWriteInputTokens: "0",
      outputTokens: "3",
      reasoningOutputTokens: "1",
      inputTokensReported: true,
      cacheReadInputTokensReported: true,
      cacheWriteInputTokensReported: false,
      outputTokensReported: true,
      reasoningOutputTokensReported: true,
      firstEventMillisReported: true,
      firstEventMillis: 82,
      completionMillis: 640,
      requestShape: "INITIAL",
      requestShapeChangeReasons: [],
      commonPrefixMessages: 0,
      requestMessages: 3,
      contextManifestDigest: "c".repeat(64),
      contextManifestSources: ["system-authority", "user-input"],
      contextManifestMessages: 3,
      contextManifestContextMessages: 0,
      contextManifestProjectionTaggedMessages: 0,
      contextManifestToolDefinitions: 4,
      contextProjectionCount: 1,
      contextProjections: [{
        revision: "capacity-v1",
        status: "PROJECTED",
        reason: "OVER_HIGH_WATERMARK",
        inputMessages: 4,
        outputMessages: 3,
        projectedToolResults: 2,
        inputTokenEstimate: "1200",
        outputTokenEstimate: "800",
        savedTokenEstimate: "400",
        inputSha256: "a".repeat(64),
        outputSha256: "b".repeat(64),
        sourceRefCount: 2,
        sourceRefsTruncated: false,
      }],
    } as const;
    let approvalId = "";
    let runPrompt = "";
    const controlTexts: string[] = [];
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      const id = String(request.id);
      switch (request.method) {
        case "initialize":
          transport.send({
            jsonrpc: "2.0",
            id,
            result: {
              protocolVersion: "2",
              runtimeVersion: "fixture-runtime",
              lifecycle: "multi-task-process",
      retainedRunIds: [],
              negotiated: capabilities(),
              capabilities: {
                ...capabilities(),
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
                planRuns: true,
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
              productHost: productHost(),
            },
          }, true);
          transport.send(event("initialized", "", 1, {}, true));
          break;
        case "run/start":
          runPrompt = submissionText((request.params as Record<string, unknown>).prompt);
          expect((request.params as Record<string, unknown>).collaborationMode).toBe("DEFAULT");
          transport.send({
            jsonrpc: "2.0",
            id,
            result: {
              runId: "run_fixture",
              inputId: (request.params as Record<string, unknown>).inputId,
              outcome: "STARTED",
            },
          });
          transport.send(event(
            "run/started",
            "run_fixture",
            1,
            { state: "RUNNING" },
            false,
          ));
          approvalId = "approval_fixture";
          transport.send(event(
            "approval/requested",
            "run_fixture",
            2,
            { approvalId, representable: true },
            false,
          ));
          break;
        case "run/steer":
        case "run/followUp":
          controlTexts.push(submissionText(
            (request.params as Record<string, unknown>).prompt,
          ));
          transport.send({
            jsonrpc: "2.0",
            id,
            result: {
              accepted: true,
              reason: "accepted",
              inputId: (request.params as Record<string, unknown>).inputId,
              placement: request.method === "run/steer"
                ? "STEERING"
                : "FOLLOW_UP",
            },
          });
          break;
        case "approval/respond":
          transport.send({
            jsonrpc: "2.0",
            id,
            result: { accepted: true, reason: "delivered" },
          });
          transport.send(event(
            "approval/resolved",
            "run_fixture",
            3,
            { outcome: "APPROVED" },
            true,
          ));
          transport.send(event(
            "assistant/final-chunk",
            "run_fixture",
            4,
            { index: 0, text: "done " },
            false,
          ));
          transport.send(event(
            "assistant/final-chunk",
            "run_fixture",
            5,
            { index: 1, text: "😀" },
            false,
          ));
          transport.send(event(
            "assistant/final",
            "run_fixture",
            6,
            { characters: finalText.length, chunks: 2, sha256: digest },
            true,
          ));
          transport.send(event(
            "run/failed",
            "run_fixture",
            7,
            {
              status: "PARTIAL",
              reasonCode: "code.change-required",
              finalTextSha256: digest,
              finalTextCharacters: finalText.length,
              finalTextChunks: 2,
              usage: {
                inputTokens: "12",
                outputTokens: "3",
                cost: "0.0042",
                inputTokensReported: true,
                outputTokensReported: true,
                costReported: true,
                complete: true,
                cacheReadInputTokens: "9",
                cacheWriteInputTokens: "0",
                reasoningOutputTokens: "1",
                contextWindowTokens: "1000000",
                contextWindowMode: "SHARED",
                promptCacheMode: "AUTOMATIC_PREFIX",
                cacheReadInputTokensReported: true,
                cacheWriteInputTokensReported: false,
                reasoningOutputTokensReported: true,
                latestCallSettled: true,
                latestInputTokens: "12",
                latestCacheReadInputTokens: "9",
                latestCacheWriteInputTokens: "0",
                latestOutputTokens: "3",
                latestReasoningOutputTokens: "1",
                latestInputTokensReported: true,
                latestCacheReadInputTokensReported: true,
                latestCacheWriteInputTokensReported: false,
                latestOutputTokensReported: true,
                latestReasoningOutputTokensReported: true,
                providerCalls: 1,
                settledProviderCalls: 1,
                unsettledProviderCalls: 0,
                providerNormalizationFailures: 0,
                providerRetryAttempts: 0,
                providerRetryScheduledAttempts: 0,
                providerRetryBackoffMillis: "0",
                providerRetryFailureCodes: [],
                requestTransitions: 0,
                appendOnlyRequestTransitions: 0,
                requestShapeChanges: 0,
                requestShapeChangeReasons: [],
                providerCallEvidenceLimit: 128,
                providerCallEvidenceOmitted: 0,
                providerCallEvidenceComplete: true,
                providerCallEvidence: [providerCallEvidence],
                contextProjectionDecisions: 1,
                contextProjectionApplications: 1,
                projectedToolResults: 2,
                contextProjectionInputTokenEstimate: "1200",
                contextProjectionOutputTokenEstimate: "800",
                contextProjectionSavedTokenEstimate: "400",
                contextProjectionSourceRefsTruncated: false,
                latestContextProjectionInputSha256: "a".repeat(64),
                latestContextProjectionOutputSha256: "b".repeat(64),
                firstEventP95Millis: 82,
                completionP95Millis: 640,
              },
            },
            true,
          ));
          break;
        case "session/list":
          transport.send({
            jsonrpc: "2.0",
            id,
            result: { sessions: [], nextCursor: "", totalSessions: 0 },
          });
          break;
        case "runtime/shutdown":
          transport.send({
            jsonrpc: "2.0",
            id,
            result: { accepted: true },
          });
          // Reproduce an owned Runtime process that exits immediately after
          // physically writing its acknowledgement.
          transport.endOutput();
          break;
        default:
          throw new Error(`Unexpected fixture method: ${String(request.method)}`);
      }
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "typescript-test",
    });
    const observed: AppEvent[] = [];
    client.onEvent((value) => observed.push(value));

    const initialized = await client.initialize();
    expect(initialized.result.runtimeVersion).toBe("fixture-runtime");
    expect(initialized.event.type).toBe("initialized");
    const started = await client.startRun({
      prompt: plainPromptSubmission("  test\r\n    exactly  "),
      inputId: "msg_fixture_start",
      sessionId: "",
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: {},
    });
    expect(runPrompt).toBe("  test\r\n    exactly  ");
    expect(await client.steer({
      runId: started.runId,
      inputId: "msg_control_steer",
      prompt: plainPromptSubmission("  steer\n    exactly  "),
    })).toEqual({
      accepted: true,
      reason: "accepted",
      inputId: "msg_control_steer",
      placement: "STEERING",
    });
    expect(await client.followUp({
      runId: started.runId,
      inputId: "msg_control_follow_up",
      prompt: plainPromptSubmission("\tfollow up\n  exactly  "),
    })).toEqual({
      accepted: true,
      reason: "accepted",
      inputId: "msg_control_follow_up",
      placement: "FOLLOW_UP",
    });
    expect(controlTexts).toEqual([
      "  steer\n    exactly  ",
      "\tfollow up\n  exactly  ",
    ]);
    expect(await client.listSessions({ limit: 1, archived: false, cursor: "" })).toEqual({
      sessions: [],
      nextCursor: "",
      totalSessions: 0,
    });
    await eventually(() => approvalId.length > 0);
    const acknowledgement = await client.respondApproval({
      approvalId,
      outcome: "APPROVED",
      scope: "ONCE",
      actor: "test",
      reason: "exact call reviewed",
    });
    expect(acknowledgement.accepted).toBeTrue();
    const terminal = await client.waitForTerminal(started.runId);
    expect(terminal.finalText).toBe(finalText);
    expect(terminal.event.type).toBe("run/failed");
    expect(terminal.usage).toEqual({
      inputTokens: "12",
      outputTokens: "3",
      cost: "0.0042",
      inputTokensReported: true,
      outputTokensReported: true,
      costReported: true,
      complete: true,
      cacheReadInputTokens: "9",
      cacheWriteInputTokens: "0",
      reasoningOutputTokens: "1",
      contextWindowTokens: "1000000",
      contextWindowMode: "SHARED",
      promptCacheMode: "AUTOMATIC_PREFIX",
      cacheReadInputTokensReported: true,
      cacheWriteInputTokensReported: false,
      reasoningOutputTokensReported: true,
      latestCallSettled: true,
      latestInputTokens: "12",
      latestCacheReadInputTokens: "9",
      latestCacheWriteInputTokens: "0",
      latestOutputTokens: "3",
      latestReasoningOutputTokens: "1",
      latestInputTokensReported: true,
      latestCacheReadInputTokensReported: true,
      latestCacheWriteInputTokensReported: false,
      latestOutputTokensReported: true,
      latestReasoningOutputTokensReported: true,
      providerCalls: 1,
      settledProviderCalls: 1,
      unsettledProviderCalls: 0,
      providerNormalizationFailures: 0,
      providerRetryAttempts: 0,
      providerRetryScheduledAttempts: 0,
      providerRetryBackoffMillis: "0",
      providerRetryFailureCodes: [],
      requestTransitions: 0,
      appendOnlyRequestTransitions: 0,
      requestShapeChanges: 0,
      requestShapeChangeReasons: [],
      providerCallEvidenceLimit: 128,
      providerCallEvidenceOmitted: 0,
      providerCallEvidenceComplete: true,
      providerCallEvidence: [providerCallEvidence],
      contextProjectionDecisions: 1,
      contextProjectionApplications: 1,
      projectedToolResults: 2,
      contextProjectionInputTokenEstimate: "1200",
      contextProjectionOutputTokenEstimate: "800",
      contextProjectionSavedTokenEstimate: "400",
      contextProjectionSourceRefsTruncated: false,
      latestContextProjectionInputSha256: "a".repeat(64),
      latestContextProjectionOutputSha256: "b".repeat(64),
      firstEventP95Millis: 82,
      completionP95Millis: 640,
    });
    expect(observed.map((value) => value.sequence).filter((_, index) => index > 0))
      .toContain(7);

    const shutdown = await client.shutdown();
    expect(shutdown.result.accepted).toBeTrue();
    expect(shutdown.exit.code).toBe(0);
    expect(methods).toEqual([
      "initialize",
      "run/start",
      "run/steer",
      "run/followUp",
      "session/list",
      "approval/respond",
      "runtime/shutdown",
    ]);
  });

  for (const [name, answer] of [
    ["surrounding spaces", "  Keep 3 attempts  "],
    ["multiline human content", "\tKeep 3 attempts\nthen stop  "],
    ["nonbreaking spaces", "\u00a0Keep 3 attempts\u00a0"],
  ]) {
    test(`question answer preserves ${name} exactly`, async () => {
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") {
          respondInitialize(transport, request);
        } else if (request.method === "question/answer") {
          expect(request.params).toEqual({ interactionId: "question-exact", answer });
          transport.send({
            jsonrpc: "2.0", id: request.id,
            result: { accepted: true, reason: "answer accepted" },
          });
        } else {
          throw new Error("Unexpected question fixture request");
        }
      });
      const client = new LongoAppClient(transport, { clientVersion: "exact-question-content" });
      try {
        await client.initialize();
        expect((await client.answerQuestion({ interactionId: "question-exact", answer: answer! })).accepted)
          .toBeTrue();
      } finally {
        await client.close();
      }
    });
  }

  for (const [name, answer] of [
    ["empty", ""], ["blank", " \t\n"], ["NUL", "Keep\0attempts"], ["oversized", "a".repeat(4_097)],
  ]) {
    test(`question answer rejects ${name} content before a write`, async () => {
      const methods: string[] = [];
      const transport = new MemoryTransport(async (request) => {
        methods.push(String(request.method));
        if (request.method === "initialize") respondInitialize(transport, request);
        else throw new Error("Invalid answer reached the transport");
      });
      const client = new LongoAppClient(transport, { clientVersion: "question-content-bounds" });
      try {
        await client.initialize();
        expect(() => client.answerQuestion({ interactionId: "question-exact", answer: answer! })).toThrow(TypeError);
        expect(methods).toEqual(["initialize"]);
      } finally {
        await client.close();
      }
    });
  }

  test("answers one exact negotiated Product question", async () => {
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "question/answer") {
        expect(request.params).toEqual({
          interactionId: "question-exact",
          answer: "Use SQLite for the local fixture",
        });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true, reason: "answer accepted" },
        });
      }
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "question-answer-test",
    });

    await client.initialize();
    const acknowledgement = await client.answerQuestion({
      interactionId: "question-exact",
      answer: "Use SQLite for the local fixture",
    });

    expect(acknowledgement.accepted).toBeTrue();
    expect(acknowledgement.reason).toBe("answer accepted");
    expect(methods).toEqual(["initialize", "question/answer"]);
    await client.close();
  });

  for (const scenario of [
    {
      name: "preserves nanosecond session ordering within one millisecond",
      ids: ["session_b", "session_a"],
      times: ["2026-10-25T01:00:00.123900000Z", "2026-10-25T01:00:00.123100000Z"],
      accepted: true,
    },
    {
      name: "orders a fractional instant after the exact second",
      ids: ["session_b", "session_a"],
      times: ["2026-10-25T01:00:00.000000001Z", "2026-10-25T01:00:00Z"],
      accepted: true,
    },
    {
      name: "uses identity ordering only for equal full-precision instants",
      ids: ["session_a", "session_b"],
      times: ["2026-10-25T01:00:00.1Z", "2026-10-25T01:00:00.100000000Z"],
      accepted: true,
    },
    {
      name: "rejects reversed nanosecond order despite ascending identities",
      ids: ["session_a", "session_b"],
      times: ["2026-10-25T01:00:00.123100000Z", "2026-10-25T01:00:00.123900000Z"],
      accepted: false,
    },
    {
      name: "rejects a nonexistent calendar date instead of normalizing it",
      ids: ["session_a", "session_b"],
      times: ["2025-02-29T01:00:00Z", "2025-02-28T01:00:00Z"],
      accepted: false,
    },
    {
      name: "rejects hour 24 instead of normalizing it to the next date",
      ids: ["session_a", "session_b"],
      times: ["2026-10-25T24:00:00Z", "2026-10-25T23:00:00Z"],
      accepted: false,
    },
    {
      name: "accepts a real leap day with full nanosecond precision",
      ids: ["session_b", "session_a"],
      times: ["2024-02-29T01:00:00.000000001Z", "2024-02-29T01:00:00Z"],
      accepted: true,
    },
    {
      name: "rejects reversed identities at equal instants",
      ids: ["session_b", "session_a"],
      times: ["2026-10-25T01:00:00Z", "2026-10-25T01:00:00.000000000Z"],
      accepted: false,
    },
  ]) {
    test(scenario.name, async () => {
      const summaries = scenario.ids.map((sessionId, index) => ({
        sessionId,
        title: "Exact timestamp",
        updatedAt: scenario.times[index],
        messageCount: 1,
        provider: "deepseek",
        model: "deepseek-v4-pro",
        reasoningEffort: "max",
        maxOutputTokens: 131_072,
        completion: "COMPLETED",
        continuation: "NORMAL",
        forkedFromSessionId: "",
        forkedFromVersion: 0,
        taskOutcome: "ANSWERED",
        executionEnvironment: "LOCAL",
      }));
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") {
          respondInitialize(transport, request);
        } else if (request.method === "session/list") {
          transport.send({
            jsonrpc: "2.0",
            id: request.id,
            result: { sessions: summaries, nextCursor: "", totalSessions: 2 },
          });
        } else {
          throw new Error(`Unexpected fixture method: ${String(request.method)}`);
        }
      });
      const client = new LongoAppClient(transport, { clientVersion: "instant-order-test" });
      try {
        await client.initialize();
        const result = client.listSessions({ limit: 2, archived: false, cursor: "" });
        if (scenario.accepted) {
          expect((await result).sessions.map((session) => session.sessionId)).toEqual(scenario.ids);
        } else {
          await expect(result).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
        }
      } finally {
        await client.close();
      }
    });
  }

  test("validates bounded newest-first project session summaries", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessions: [{
              sessionId: "session_recent",
              title: "\u3000修复协议\u00a0",
              updatedAt: "2026-08-09T11:00:00Z",
              messageCount: 4,
              provider: "deepseek",
              model: "deepseek-v4-pro",
              reasoningEffort: "max",
              maxOutputTokens: 131_072,
              completion: "INCOMPLETE",
              continuation: "RECOVERY_REQUIRED",
              forkedFromSessionId: "",
              forkedFromVersion: 0,
              taskOutcome: "INCOMPLETE",
              executionEnvironment: "LOCAL",
            }, {
              sessionId: "session_older",
              title: "Inspect the workspace",
              updatedAt: "2026-08-09T10:00:00Z",
              messageCount: 2,
              provider: "deepseek",
              model: "deepseek-v4-pro",
              reasoningEffort: "max",
              maxOutputTokens: 131_072,
              completion: "COMPLETED",
              continuation: "NORMAL",
              forkedFromSessionId: "",
              forkedFromVersion: 0,
              taskOutcome: "ANSWERED",
              executionEnvironment: "LOCAL",
            }],
            nextCursor: "cGFnZTI",
            totalSessions: 3,
          },
        });
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-list-test",
    });
    await client.initialize();

    const result = await client.listSessions({ limit: 2, archived: false, cursor: "" });

    expect(result.sessions.map((session) => session.sessionId)).toEqual([
      "session_recent",
      "session_older",
    ]);
    expect(result.sessions[0]?.title).toBe("\u3000修复协议\u00a0");
    expect(result.sessions[0]?.messageCount).toBe(4);
    expect(result.sessions[0]?.model).toBe("deepseek-v4-pro");
    expect(result.sessions[0]?.reasoningEffort).toBe("max");
    expect(result.sessions[0]?.completion).toBe("INCOMPLETE");
    expect(result.nextCursor).toBe("cGFnZTI");
    expect(result.totalSessions).toBe(3);
    await client.shutdown();
  });

  test("validates a current-project-first bounded project task catalog", async () => {
    const task = {
      sessionId: "session_recent",
      title: "Fix the protocol",
      updatedAt: "2026-08-09T11:00:00Z",
      messageCount: 4,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "max",
      maxOutputTokens: 131_072,
      completion: "COMPLETED",
      continuation: "NORMAL",
      forkedFromSessionId: "",
      forkedFromVersion: 0,
      taskOutcome: "CHANGES_READY",
      executionEnvironment: "LOCAL",
    } as const;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "project/list") {
        expect(request.params).toEqual({ projectLimit: 8, sessionLimit: 6 });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            projects: [{
              workspacePath: "/tmp/longo",
              name: "longo",
              updatedAt: task.updatedAt,
              sessions: [task],
            }, {
              workspacePath: "/tmp/durable",
              name: "durable",
              updatedAt: "1970-01-01T00:00:00Z",
              sessions: [],
            }],
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, { clientVersion: "project-list-test" });
    await client.initialize();

    const result = await client.listProjects({ projectLimit: 8, sessionLimit: 6 });

    expect(result.projects.map((project) => project.name)).toEqual(["longo", "durable"]);
    expect(result.projects[0]?.sessions[0]?.sessionId).toBe("session_recent");
    await client.close();
  });

  test("checks the exact Java-authoritative Provider without Renderer-supplied fields", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "provider/status") {
        expect(request.params).toEqual({});
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            provider: "deepseek",
            model: "deepseek-v4-pro",
            status: "READY",
            checkedAt: "2026-08-24T04:10:00Z",
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, { clientVersion: "provider-status-test" });
    await client.initialize();

    const result = await client.readProviderStatus({});

    expect(result).toEqual({
      provider: "deepseek",
      model: "deepseek-v4-pro",
      status: "READY",
      checkedAt: "2026-08-24T04:10:00Z",
    });
    await client.close();
  });

  test("searches the bounded Java-authoritative task directory across projects", async () => {
    const task = {
      sessionId: "session_durable",
      title: "Review Durable recovery boundary",
      updatedAt: "2026-08-09T11:00:00Z",
      messageCount: 4,
      provider: "deepseek",
      model: "deepseek-v4-flash",
      reasoningEffort: "high",
      maxOutputTokens: 65_536,
      completion: "COMPLETED",
      continuation: "NORMAL",
      forkedFromSessionId: "",
      forkedFromVersion: 0,
      taskOutcome: "ANSWERED",
      executionEnvironment: "LOCAL",
    } as const;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "project/taskSearch") {
        expect(request.params).toMatchObject({ query: "Durable", limit: 30, archived: false });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            matches: [{
              workspacePath: "/tmp/compileflow",
              projectName: "compileflow",
              session: task,
            }],
            totalMatches: 1,
            truncated: false,
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, { clientVersion: "project-task-search-test" });
    await client.initialize();

    const result = await client.searchProjectTasks({ query: "Durable", limit: 30, archived: false });

    expect(result.matches[0]?.workspacePath).toBe("/tmp/compileflow");
    expect(result.matches[0]?.session.sessionId).toBe("session_durable");
    expect(result.truncated).toBeFalse();
    const request = { query: "Durable", limit: 30, archived: false };
    expect(await client.searchProjectTasks({ ...request, workspacePath: "/tmp/compileflow" })).toEqual(result);
    expect(() => client.searchProjectTasks({ ...request, workspacePath: " /tmp/compileflow" })).toThrow();
    await expect(client.searchProjectTasks({ ...request, workspacePath: "/tmp/other" })).rejects.toThrow("invalid task match");
    await client.close();
  });

  test("normalizes and validates an exact persisted Session rename", async () => {
    let acceptedTitle = "";
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/rename") {
        acceptedTitle = String((request.params as { title?: unknown }).title);
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            renamed: true,
            sessionId: "session_recent",
            title: acceptedTitle,
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-rename-test",
    });
    await client.initialize();

    const result = await client.renameSession({
      sessionId: "session_recent",
      title: "  修复协议  \n  恢复流程  ",
    });

    expect(acceptedTitle).toBe("修复协议 恢复流程");
    expect(result).toEqual({
      renamed: true,
      sessionId: "session_recent",
      title: "修复协议 恢复流程",
    });
    const persistedTitle = "\u3000审查报告\u00a0";
    const raw = await client.request("session/rename", { sessionId: "session_recent", title: persistedTitle });
    expect(raw.title).toBe(persistedTitle);
    await client.close();
  });

  test("rejects a mismatched Session rename result", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/rename") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            renamed: true,
            sessionId: "session_other",
            title: "Wrong Session",
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-rename-mismatch-test",
    });
    await client.initialize();

    await expect(client.renameSession({
      sessionId: "session_expected",
      title: "Expected title",
    })).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
  });

  test.each(["session_recent", "\u00a0session_recent\u00a0"])("binds archive to exact Session %s", async (sessionId) => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/archive") {
        expect(request.params).toEqual({ sessionId, archived: true });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { found: true, sessionId, archived: true },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-archive-test",
    });
    await client.initialize();

    for (const sessionId of [" session_recent", "session_recent\u0000", "\tsession_recent"]) {
      expect(() => client.archiveSession({ sessionId, archived: true })).toThrow();
      expect(() => client.deleteSession({ sessionId })).toThrow();
    }
    await expect(client.archiveSession({
      sessionId,
      archived: true,
    })).resolves.toEqual({ found: true, sessionId, archived: true });
  });

  test("binds irreversible Session deletion to the exact requested identity", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/delete") {
        expect(request.params).toEqual({ sessionId: "session_recent" });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { deleted: true, sessionId: "session_recent", cleanupPending: false },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-delete-test",
    });
    await client.initialize();

    await expect(client.deleteSession({ sessionId: "session_recent" }))
      .resolves.toEqual({ deleted: true, sessionId: "session_recent", cleanupPending: false });
  });

  test("searches Java-authoritative bounded workspace references", async () => {
    const identity = `workspace-ref:${"a".repeat(64)}`;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "workspace/reference/search") {
        expect(request.params).toEqual({
          sessionId: "",
          query: "OrderService",
          kinds: ["FILE", "DIRECTORY"],
          limit: 20,
        });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            query: "OrderService",
            coverage: "COMPLETE",
            totalMatches: 1,
            truncated: false,
            truncationReasons: [],
            candidates: [{
              id: identity,
              kind: "FILE",
              path: "src/main/java/example/OrderService.java",
              label: "OrderService.java",
              bytes: 128,
            }],
          },
        });
        return;
      }
      if (request.method === "workspace/file/preview") {
        expect(request.params).toEqual({
          sessionId: "",
          referenceId: identity,
          path: "src/main/java/example/OrderService.java",
          startLine: 1,
          maxLines: 80,
          maxBytes: 16_384,
        });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            referenceId: identity,
            path: "src/main/java/example/OrderService.java",
            sha256: "b".repeat(64),
            totalBytes: 28,
            startLine: 1,
            endLine: 1,
            totalLines: 1,
            truncated: false,
            content: "final class OrderService {}",
          },
        });
        return;
      }
      throw new Error(`Unexpected method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "workspace-reference-test",
    });
    await client.initialize();

    const result = await client.searchWorkspaceReferences({
      sessionId: "",
      query: "OrderService",
      kinds: ["FILE", "DIRECTORY"],
      limit: 20,
    });
    expect(result.candidates[0]?.id).toBe(identity);
    expect(result.candidates[0]?.path).toBe(
      "src/main/java/example/OrderService.java",
    );
    const preview = await client.previewWorkspaceFile({
      sessionId: "",
      referenceId: identity,
      path: "src/main/java/example/OrderService.java",
      startLine: 1,
      maxLines: 80,
      maxBytes: 16_384,
    });
    expect(preview.content).toContain("OrderService");
  });

  test("opens an explicit task file without browser-generated reference IDs", async () => {
    const params = { sessionId: "task-worktree", path: "/task/src/Foo.java", startLine: 42, maxLines: 20, maxBytes: 1024 };
    const valid = { referenceId: `workspace-ref:${"a".repeat(64)}`, path: "src/Foo.java",
      sha256: "b".repeat(64), totalBytes: 100, startLine: 42, endLine: 42, totalLines: 60, truncated: true, content: "target line" };
    let result: Record<string, unknown> = valid;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") { respondInitialize(transport, request); return; }
      expect(request.method).toBe("workspace/file/open");
      expect(request.params).toEqual(params);
      transport.send({ jsonrpc: "2.0", id: request.id, result });
    });
    const client = new LongoAppClient(transport, { clientVersion: "file-open-test" });
    expect(() => client.openWorkspaceFile(params)).toThrow();
    await client.initialize();
    expect(await client.openWorkspaceFile(params)).toEqual(valid);
    expect(() => client.openWorkspaceFile({ ...params, maxBytes: 0 })).toThrow();
    expect(() => client.openWorkspaceFile({ ...params, path: "bad\npath" })).toThrow();
    expect(() => client.openWorkspaceFile({ ...params, referenceId: "forged" } as typeof params)).toThrow();
    for (const change of [{ path: "../outside" }, { referenceId: "forged" }, { startLine: 1 }, { endLine: 62, totalLines: 63 },
      { content: "x".repeat(1025) }, { unexpected: true }]) {
      result = { ...valid, ...change };
      const invalidTransport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") { respondInitialize(invalidTransport, request); return; }
        invalidTransport.send({ jsonrpc: "2.0", id: request.id, result });
      });
      const invalidClient = new LongoAppClient(invalidTransport, { clientVersion: "invalid-file-open" });
      await invalidClient.initialize();
      await expect(invalidClient.openWorkspaceFile(params)).rejects.toThrow();
    }
  });

  test("controls one bounded task-scoped interactive terminal", async () => {
    const terminal = {
      terminalId: "terminal-1",
      sessionId: "session-terminal",
      title: "zsh",
      status: "RUNNING",
      outputCursor: 5,
      exitCode: -1,
    } as const;
    const transport = new MemoryTransport(async (request) => {
      const id = request.id;
      switch (request.method) {
        case "initialize":
          respondInitialize(transport, request);
          break;
        case "terminal/list":
          transport.send({ jsonrpc: "2.0", id, result: { terminals: [terminal] } });
          break;
        case "terminal/open":
          transport.send({ jsonrpc: "2.0", id, result: {
            terminal: { ...terminal, terminalId: "terminal-2", outputCursor: 0 },
            output: "",
            nextCursor: 0,
            truncated: false,
          } });
          break;
        case "terminal/read":
          transport.send({ jsonrpc: "2.0", id, result: {
            terminal,
            output: "hello",
            nextCursor: 5,
            truncated: false,
          } });
          break;
        case "terminal/write":
          transport.send({ jsonrpc: "2.0", id, result: { terminalId: "terminal-1", accepted: true } });
          break;
        case "terminal/resize":
          transport.send({ jsonrpc: "2.0", id, result: {
            terminalId: "terminal-1", columns: 100, rows: 30, accepted: true,
          } });
          break;
        case "terminal/close":
          transport.send({ jsonrpc: "2.0", id, result: { terminalId: "terminal-1", closed: true } });
          break;
        default:
          throw new Error(`Unexpected terminal fixture method: ${String(request.method)}`);
      }
    });
    const client = new LongoAppClient(transport, { clientVersion: "typescript-test" });
    await client.initialize();

    expect(await client.listTerminals({ sessionId: "session-terminal" })).toEqual({ terminals: [terminal] });
    expect((await client.openTerminal({ sessionId: "session-terminal", columns: 80, rows: 24 }))
      .terminal.terminalId).toBe("terminal-2");
    expect((await client.readTerminal({ terminalId: "terminal-1", cursor: 0, maxCharacters: 100 })).output)
      .toBe("hello");
    expect((await client.writeTerminal({ terminalId: "terminal-1", input: "pwd\r" })).accepted).toBeTrue();
    expect((await client.resizeTerminal({ terminalId: "terminal-1", columns: 100, rows: 30 })).accepted).toBeTrue();
    expect((await client.closeTerminal({ terminalId: "terminal-1" })).closed).toBeTrue();
    await client.close();
  });

  for (const method of ["open", "read"] as const) {
    test(`terminal ${method} only advances over delivered text or explicit truncation`, async () => {
      const cursor = method === "open" ? 0 : 3;
      const terminal = { terminalId: "terminal-1", sessionId: "session-terminal", title: "sh",
        status: "RUNNING", outputCursor: 12, exitCode: -1 } as const;
      for (const [nextCursor, truncated, valid] of [
        [cursor + 2, false, true], [cursor + 5, true, true], [cursor + 5, false, false],
        [cursor + 2, true, false], [cursor + 1, false, false],
      ] as const) {
        const result = { terminal, output: "🟢", nextCursor, truncated };
        const transport = new MemoryTransport(async request => {
          if (request.method === "initialize") respondInitialize(transport, request);
          else transport.send({ jsonrpc: "2.0", id: request.id, result });
        });
        const client = new LongoAppClient(transport, { clientVersion: "terminal-cursor-test" });
        try {
          await client.initialize();
          const page = method === "open"
            ? client.openTerminal({ sessionId: terminal.sessionId, columns: 80, rows: 24 })
            : client.readTerminal({ terminalId: terminal.terminalId, cursor, maxCharacters: 10 });
          if (valid) expect(await page).toEqual(result);
          else await expect(page).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
        } finally { await client.close(); }
      }
    });
  }

  test("creates one Host-owned managed worktree for an exact fresh task", async () => {
    const sessionId = "session-worktree";
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      expect(request.method).toBe("workspace/worktree/create");
      expect(request.params).toEqual({ sessionId });
      transport.send({
        jsonrpc: "2.0",
        id: request.id,
        result: {
          sessionId,
          workspacePath: "/worktrees/project/nested",
          repositoryRoot: "/workspaces/project",
          baseBranch: "main",
          baseCommit: "a".repeat(40),
          sourceDirty: true,
        },
      });
    });
    const client = new LongoAppClient(transport, { clientVersion: "worktree-test" });
    await client.initialize();

    const result = await client.createManagedWorktree({ sessionId });
    expect(result.sessionId).toBe(sessionId);
    expect(result.baseBranch).toBe("main");
    expect(result.sourceDirty).toBeTrue();
    await client.close();
  });

  test("binds reusable workspace search and stop to one exact Host session", async () => {
    const searchSessionId = `workspace-search:${"a".repeat(32)}`;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "workspace/reference/searchSession") {
        expect(request.params).toEqual({
          sessionId: "session-worktree",
          searchSessionId,
          query: "agent",
          kinds: ["FILE"],
          limit: 20,
        });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            query: "agent",
            coverage: "COMPLETE",
            totalMatches: 0,
            truncated: false,
            truncationReasons: [],
            candidates: [],
          },
        });
        return;
      }
      if (request.method === "workspace/reference/searchSession/stop") {
        expect(request.params).toEqual({ sessionId: "session-worktree", searchSessionId });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { searchSessionId, stopped: true },
        });
        return;
      }
      throw new Error(`Unexpected method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "workspace-search-session-test",
    });
    await client.initialize();

    await expect(client.searchWorkspaceReferencesInSession({
      sessionId: "session-worktree",
      searchSessionId,
      query: "agent",
      kinds: ["FILE"],
      limit: 20,
    })).resolves.toMatchObject({ query: "agent", totalMatches: 0 });
    await expect(client.stopWorkspaceReferenceSearch({ sessionId: "session-worktree", searchSessionId }))
      .resolves.toEqual({ searchSessionId, stopped: true });
  });

  test("searches Java-authoritative Agent Skill metadata", async () => {
    const identity = `skill-ref:${"c".repeat(64)}`;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "skill/catalog/search") {
        expect(request.params).toEqual({ query: "java", limit: 20 });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            query: "java",
            catalogDigest: "d".repeat(64),
            coverage: "COMPLETE",
            totalMatches: 1,
            truncated: false,
            truncationReasons: [],
            candidates: [{
              id: identity,
              skillId: "java-review",
              label: "java-review",
              description: "Review Java changes.",
              version: "1.0.0",
              packageDigest: "e".repeat(64),
              scope: "PROJECT",
              resourceCount: 2,
            }],
          },
        });
        return;
      }
      throw new Error(`Unexpected method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "skill-catalog-test",
    });
    await client.initialize();

    const result = await client.searchAgentSkills({
      query: "java",
      limit: 20,
    });
    expect(result.catalogDigest).toBe("d".repeat(64));
    expect(result.candidates[0]?.id).toBe(identity);
    expect(result.candidates[0]?.scope).toBe("PROJECT");
  });

  test("validates Runtime-owned Session and project grants with exact revocation receipts", async () => {
    const scopeId = `grant_${"a".repeat(32)}`;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "approval/grant/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessionId: "session-grants",
            grants: [{
              scopeId,
              kind: "TOOL",
              label: "All apply_patch calls in this Runtime Session",
              actor: "terminal-user",
              grantedAt: "2026-08-11T04:00:00Z",
              lifetime: "RUNTIME_SESSION",
            }, {
              scopeId: `grant_${"b".repeat(32)}`,
              kind: "EXACT_CALL",
              label: "This exact command in this canonical workspace",
              actor: "terminal-user",
              grantedAt: "2026-08-11T04:01:00Z",
              lifetime: "PROJECT",
            }],
          },
        });
        return;
      }
      if (request.method === "approval/grant/revoke") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessionId: "session-grants",
            scopeId,
            revoked: true,
          },
        });
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-grant-test",
    });
    await client.initialize();

    const listed = await client.listApprovalGrants({
      sessionId: "session-grants",
    });
    expect(listed.grants[0]).toMatchObject({
      scopeId,
      kind: "TOOL",
      lifetime: "RUNTIME_SESSION",
    });
    expect(listed.grants[1]).toMatchObject({
      kind: "EXACT_CALL",
      lifetime: "PROJECT",
    });
    expect(await client.revokeApprovalGrant({
      sessionId: "session-grants",
      scopeId,
    })).toEqual({
      sessionId: "session-grants",
      scopeId,
      revoked: true,
    });
    expect(() => client.respondApproval({
      approvalId: "approval-invalid-scope",
      outcome: "DENIED",
      scope: "SESSION",
      actor: "terminal-user",
      reason: "Denied",
    })).toThrow("valid exact decision and scope");
    expect(() => client.respondApproval({
      approvalId: "approval-unsafe-actor",
      outcome: "APPROVED",
      scope: "SESSION",
      actor: "unsafe\u2028actor",
      reason: "Invalid audit actor",
    })).toThrow(TypeError);
    await client.shutdown();
  });

  for (const [label, reason] of [
    ["multiline", "Denied this command.\n\tUse the read-only alternative."],
    ["non-breaking boundary spaces", "\u00A0Reviewed without losing boundary spaces\u00A0"],
    ["maximum length", "r".repeat(1024)],
  ] as const) {
    test(`approval reason retains ${label} through the request and live/cold receipt`, async () => {
      const submitted: string[] = [];
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") {
          respondInitialize(transport, request);
          return;
        }
        expect(request.method).toBe("approval/respond");
        submitted.push((request.params as { reason: string }).reason);
        transport.send({ jsonrpc: "2.0", id: request.id, result: { accepted: true, reason: "accepted" } });
      });
      const client = new LongoAppClient(transport, { clientVersion: "approval-reason-contract" });
      try {
        await client.initialize();
        expect(await client.respondApproval({
          approvalId: "approval-reason",
          outcome: "DENIED",
          scope: "ONCE",
          actor: "local-user",
          reason: reason,
        })).toEqual({ accepted: true, reason: "accepted" });
        expect(submitted).toEqual([reason]);
        const receipt = JSON.parse(JSON.stringify(approvalReasonReceipt(reason)));
        expect(parseApprovalReceipt(receipt, {
          sessionId: "session-reason", runId: "run-reason", turnId: "turn-reason", toolCallId: "call-reason",
        }).reason).toBe(reason);
        expect(parseApprovalReceipt(receipt).reason).toBe(reason);
      } finally {
        await client.close();
      }
    });
  }

  test("approval reason rejects unsupported text before sending and in retained receipts", async () => {
    const written: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      written.push(String(request.method));
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      transport.send({ jsonrpc: "2.0", id: request.id, result: { accepted: true, reason: "accepted" } });
    });
    const client = new LongoAppClient(transport, { clientVersion: "approval-reason-rejection" });
    try {
      await client.initialize();
      for (const reason of [
        "unsafe\u0000reason", "unsafe\u0085reason", "unsafe\u202Ereason",
        "unsafe\uD800reason", "unsafe\uDC00reason", "unsafe\u2028reason", "unsafe\u2029reason",
        "line\r\nbreak", " leading", "trailing ", "\tboundary", "boundary\n", "", "r".repeat(1025),
      ]) {
        let failure: unknown;
        try {
          const attempted = client.respondApproval({
            approvalId: "approval-reason", outcome: "DENIED", scope: "ONCE", actor: "local-user", reason,
          });
          void attempted.catch(() => {});
        } catch (cause) {
          failure = cause;
        }
        expect(failure).toBeInstanceOf(TypeError);
        expect(written).toEqual(["initialize"]);
        expect(() => parseApprovalReceipt(approvalReasonReceipt(reason))).toThrow();
      }
    } finally {
      await client.close();
    }
  });

  test("validates a bounded parent-closed Session family", async () => {
    const summary = (
      sessionId: string,
      forkedFromSessionId: string,
      forkedFromVersion: number,
    ) => ({
      sessionId,
      title: `\u00a0Task ${sessionId}\u3000`,
      updatedAt: "2026-08-09T11:00:00Z",
      messageCount: 4,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "max",
      maxOutputTokens: 131_072,
      completion: "COMPLETED",
      continuation: "NORMAL",
      forkedFromSessionId,
      forkedFromVersion,
      taskOutcome: "CHANGES_READY",
      executionEnvironment: "LOCAL",
    });
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/lineage") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            found: true,
            selectedSessionId: "session_grandchild",
            rootSessionId: "session_root",
            totalSessions: 4,
            truncated: true,
            sessions: [
              summary("session_root", "", 0),
              summary("session_branch", "session_root", 2),
              summary("session_grandchild", "session_branch", 4),
            ],
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-lineage-test",
    });
    await client.initialize();

    const result = await client.sessionLineage({
      sessionId: "session_grandchild",
      limit: 3,
    });

    expect(result.sessions[0]?.title).toBe("\u00a0Task session_root\u3000");
    expect(result.rootSessionId).toBe("session_root");
    expect(result.totalSessions).toBe(4);
    expect(result.truncated).toBeTrue();
    expect(result.sessions.map((session) => session.sessionId)).toEqual([
      "session_root",
      "session_branch",
      "session_grandchild",
    ]);
    expect(() => client.sessionLineage({
      sessionId: "session_grandchild",
      limit: 513,
    })).toThrow(TypeError);
  });

  test("rejects a Session family whose parent is not in the result", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/lineage") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            found: true,
            selectedSessionId: "session_child",
            rootSessionId: "session_root",
            totalSessions: 2,
            truncated: false,
            sessions: [{
              sessionId: "session_root",
              title: "Root task",
              updatedAt: "2026-08-09T11:00:00Z",
              messageCount: 2,
              provider: "deepseek",
              model: "deepseek-v4-pro",
              reasoningEffort: "max",
              maxOutputTokens: 131_072,
              completion: "COMPLETED",
              continuation: "NORMAL",
              forkedFromSessionId: "",
              forkedFromVersion: 0,
              taskOutcome: "CHANGES_READY",
              executionEnvironment: "LOCAL",
            }, {
              sessionId: "session_child",
              title: "Child task",
              updatedAt: "2026-08-09T12:00:00Z",
              messageCount: 4,
              provider: "deepseek",
              model: "deepseek-v4-pro",
              reasoningEffort: "max",
              maxOutputTokens: 131_072,
              completion: "COMPLETED",
              continuation: "NORMAL",
              forkedFromSessionId: "session_omitted_parent",
              forkedFromVersion: 2,
              taskOutcome: "CHANGES_READY",
              executionEnvironment: "LOCAL",
            }],
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-lineage-invalid-test",
    });
    await client.initialize();

    await expect(client.sessionLineage({
      sessionId: "session_child",
      limit: 2,
    })).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
  });

  test("validates exact session-fork lineage before exposing it", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/fork") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sourceSessionId: "session_source",
            targetSessionId: "session_target",
            sourceVersion: 4,
            provider: "deepseek",
            model: "deepseek-v4-pro",
            reasoningEffort: "max",
            maxOutputTokens: 131_072,
            createdAt: "2026-08-09T12:00:00Z",
          },
        });
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-fork-test",
    });
    await client.initialize();

    const result = await client.forkSession({
      sourceSessionId: "session_source",
      targetSessionId: "session_target",
      sourceVersion: 4,
      modelProfile: "INHERIT",
    });

    expect(result.sourceVersion).toBe(4);
    expect(result.targetSessionId).toBe("session_target");
    await client.shutdown();
  });

  test("validates a Host-issued recovery branch before exposing it", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/recover") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sourceSessionId: "session_interrupted",
            targetSessionId: "session_recovery",
            sourceVersion: 5,
            provider: "deepseek",
            model: "deepseek-v4-pro",
            reasoningEffort: "max",
            maxOutputTokens: 131_072,
            createdAt: "2026-08-11T00:00:00Z",
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-recovery-test",
    });
    await client.initialize();

    const result = await client.recoverSession({
      sourceSessionId: "session_interrupted",
      targetSessionId: "session_recovery",
      modelProfile: "INHERIT",
    });

    expect(result.sourceVersion).toBe(5);
    expect(result.targetSessionId).toBe("session_recovery");
    await client.close();
  });

  test("refuses a current-model-profile fork the Runtime did not advertise", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request, false, false);
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-profile-capability-test",
    });
    await client.initialize();

    let failure: unknown;
    try {
      client.forkSession({
        sourceSessionId: "session_source",
        targetSessionId: "session_target",
        sourceVersion: -1,
        modelProfile: "CURRENT",
      });
    } catch (cause) {
      failure = cause;
    }
    expect(failure).toMatchObject({
      reasonCode: "client.capability-unavailable",
    });
    await client.shutdown();
  });

  test("refuses a historical fork the Runtime did not advertise", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request, false, true, false);
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-history-capability-test",
    });
    await client.initialize();

    expect(() => client.forkSession({
      sourceSessionId: "session_source",
      targetSessionId: "session_history",
      sourceVersion: 2,
      modelProfile: "INHERIT",
    })).toThrow(expect.objectContaining({
      reasonCode: "client.capability-unavailable",
    }));
    expect(() => client.forkSession({
      sourceSessionId: "session_source",
      targetSessionId: "session_invalid",
      sourceVersion: 0,
      modelProfile: "INHERIT",
    })).toThrow(expect.objectContaining({
      reasonCode: "client.params-invalid",
    }));
    await client.shutdown();
  });

  test("refuses delivery recovery before sending without Runtime support", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request, false, true, true, false);
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "delivery-recovery-capability-test",
    });
    await client.initialize();

    await expect(client.startRun({
      prompt: plainPromptSubmission("Verify the carried change"),
      inputId: "msg_delivery_unavailable",
      sessionId: "session_partial",
      intent: "DELIVERY_RECOVERY",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: {},
    })).rejects.toMatchObject({
      reasonCode: "client.capability-unavailable",
    });
    await client.shutdown();
  });

  test("validates a display-safe snapshot transcript and its cursor", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/transcript") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessionId: "session_restored",
            found: true,
            snapshotVersion: 4,
            beforeSequence: 5,
            items: [{
              sequence: 1,
              runId: "run_restored",
              messageId: "message_user",
              role: "USER",
              content: "Original prompt\nwith detail",
              contentTruncated: false,
              unsafeCharactersReplaced: false,
              promptReferences: [{ type: "file", label: "src/Main.java" }],
              promptAttachments: [{
                kind: "report",
                label: "failure.log",
                mediaType: "text/plain",
                bytes: 42,
              }],
              structuredInputTruncated: false,
              toolCalls: [],
              toolCallsTruncated: false,
              inResponseTo: "",
              toolName: "",
              toolOutcome: "",
              toolErrorCode: "",
              createdAt: "2026-08-09T11:00:00Z",
            }, {
              sequence: 2,
              runId: "run_restored",
              messageId: "message_tool_intent",
              role: "ASSISTANT",
              content: "",
              contentTruncated: false,
              unsafeCharactersReplaced: false,
              promptReferences: [],
              promptAttachments: [],
              structuredInputTruncated: false,
              toolCalls: [{
                toolCallId: "call_read",
                toolName: "read_file",
                argumentsJson: '{"path":"src/Main.java"}',
                argumentsTruncated: false,
              }, {
                toolCallId: "call_large_patch",
                toolName: "apply_patch",
                argumentsJson: "",
                argumentsTruncated: true,
              }],
              toolCallsTruncated: false,
              inResponseTo: "",
              toolName: "",
              toolOutcome: "",
              toolErrorCode: "",
              createdAt: "2026-08-09T11:00:01Z",
            }, {
              sequence: 3,
              runId: "run_restored",
              messageId: "message_tool_result",
              role: "TOOL",
              content: "",
              contentTruncated: false,
              unsafeCharactersReplaced: false,
              promptReferences: [],
              promptAttachments: [],
              structuredInputTruncated: false,
              toolCalls: [],
              toolCallsTruncated: false,
              inResponseTo: "call_read",
              toolName: "read_file",
              toolOutcome: "SUCCEEDED",
              toolErrorCode: "",
              createdAt: "2026-08-09T11:00:02Z",
            }, {
              sequence: 4,
              runId: "run_restored",
              messageId: "message_assistant",
              role: "ASSISTANT",
              content: "Committed answer�",
              contentTruncated: false,
              unsafeCharactersReplaced: true,
              promptReferences: [],
              promptAttachments: [],
              structuredInputTruncated: false,
              toolCalls: [],
              toolCallsTruncated: false,
              inResponseTo: "",
              toolName: "",
              toolOutcome: "",
              toolErrorCode: "",
              createdAt: "2026-08-09T11:00:03Z",
            }],
            hasMore: false,
            nextBeforeSequence: 0,
          },
        });
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-transcript-test",
    });
    await client.initialize();

    const result = await client.readSessionTranscript({
      sessionId: "session_restored",
      snapshotVersion: -1,
      beforeSequence: 0,
      maxItems: 32,
    });

    expect(result.snapshotVersion).toBe(4);
    expect(result.items.map((item) => item.role)).toEqual([
      "USER",
      "ASSISTANT",
      "TOOL",
      "ASSISTANT",
    ]);
    expect(result.items[3]?.unsafeCharactersReplaced).toBeTrue();
    expect(result.items[1]?.toolCalls[1]).toMatchObject({
      toolCallId: "call_large_patch",
      argumentsJson: "",
      argumentsTruncated: true,
    });
    expect(result.items[0]?.promptReferences).toEqual([{ type: "file", label: "src/Main.java" }]);
    expect(result.items[0]?.promptAttachments[0]?.label).toBe("failure.log");
    await client.shutdown();
  });

  test("validates restart-safe retained Session input states", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/input/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessionId: "session_restored",
            items: [{
              inputId: "message_follow_up",
              targetRunId: "run_stopped",
              placement: "FOLLOW_UP",
              status: "PAUSED",
              revision: 3,
              preview: "Continue after review",
              previewTruncated: false,
              unsafeCharactersReplaced: false,
              createdAt: "2026-08-09T11:00:00Z",
              updatedAt: "2026-08-09T11:01:00Z",
            }],
          },
        });
        return;
      }
      if (request.method === "session/input/read") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessionId: "session_restored",
            inputId: "message_follow_up",
            structurePreserved: true,
            prompt: plainPromptSubmission("Continue after review"),
          },
        });
        return;
      }
      if (request.method === "session/input/replace") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessionId: "session_restored",
            inputId: "message_follow_up",
            outcome: "APPLIED",
            current: [{
              inputId: "message_follow_up",
              targetRunId: "run_stopped",
              placement: "FOLLOW_UP",
              status: "PAUSED",
              revision: 4,
              preview: "Run focused verification",
              previewTruncated: false,
              unsafeCharactersReplaced: false,
              createdAt: "2026-08-09T11:00:00Z",
              updatedAt: "2026-08-09T11:02:00Z",
            }],
          },
        });
        return;
      }
      if (request.method === "session/input/discard") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessionId: "session_restored",
            inputId: "message_follow_up",
            outcome: "APPLIED",
            current: [{
              inputId: "message_follow_up",
              targetRunId: "run_stopped",
              placement: "FOLLOW_UP",
              status: "DISCARDED",
              revision: 5,
              preview: "Run focused verification",
              previewTruncated: false,
              unsafeCharactersReplaced: false,
              createdAt: "2026-08-09T11:00:00Z",
              updatedAt: "2026-08-09T11:03:00Z",
            }],
          },
        });
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-input-list-test",
    });
    await client.initialize();

    const result = await client.readSessionInputs({
      sessionId: "session_restored",
    });

    expect(result.items).toHaveLength(1);
    expect(result.items[0]?.status).toBe("PAUSED");
    const retained = await client.readSessionInput({
      sessionId: "session_restored",
      inputId: "message_follow_up",
    });
    expect(retained.structurePreserved).toBeTrue();
    const replaced = await client.replaceSessionInput({
      sessionId: "session_restored",
      inputId: "message_follow_up",
      expectedRevision: 3,
      prompt: plainPromptSubmission("Run focused verification"),
    });
    expect(replaced.current[0]?.revision).toBe(4);
    const discarded = await client.discardSessionInput({
      sessionId: "session_restored",
      inputId: "message_follow_up",
      expectedRevision: 4,
    });
    expect(discarded.current[0]?.status).toBe("DISCARDED");
    await client.shutdown();
  });

  function retainedEvidenceData() {
    return {
      taskBriefRevision: 0,
      provider: "deepseek",
      model: "deepseek-v4-flash",
      reasoningEffort: "max",
      maxOutputTokens: 131_072,
      approvalPolicy: "REQUEST_APPROVAL",
      collaborationMode: "PLAN",
      executionEnvironment: "LOCAL",
      status: "ANSWERED",
      reasonCode: "code.answered",
      explanation: "Inspection answered without a workspace change",
      runtimeTermination: "COMPLETED",
      runtimeReasonCode: "runtime.completed",
      runtimeReason: "Completed",
      eventProjectionComplete: true,
      usage: {
        inputTokens: "12",
        outputTokens: "4",
        cost: "0.001",
        inputTokensReported: true,
        outputTokensReported: true,
        costReported: true,
        complete: true,
        cacheReadInputTokens: "8",
        cacheWriteInputTokens: "0",
        reasoningOutputTokens: "2",
        cacheReadInputTokensReported: true,
        cacheWriteInputTokensReported: false,
        reasoningOutputTokensReported: true,
        latestCallSettled: true,
        latestCallTerminationKind: "COMPLETED",
        latestCallFailureCode: "",
        latestCallEmittedEvent: true,
        latestCallProviderResponseObserved: true,
        latestCallCancellationRequested: false,
        latestInputTokens: "12",
        latestCacheReadInputTokens: "8",
        latestCacheWriteInputTokens: "0",
        latestOutputTokens: "4",
        latestReasoningOutputTokens: "2",
        latestInputTokensReported: true,
        latestCacheReadInputTokensReported: true,
        latestCacheWriteInputTokensReported: false,
        latestOutputTokensReported: true,
        latestReasoningOutputTokensReported: true,
        providerCalls: 1,
        settledProviderCalls: 1,
        unsettledProviderCalls: 0,
        providerNormalizationFailures: 0,
        providerRetryAttempts: 0,
        providerRetryScheduledAttempts: 0,
        providerRetryBackoffMillis: "0",
        providerRetryFailureCodes: [],
        requestTransitions: 0,
        appendOnlyRequestTransitions: 0,
        requestShapeChanges: 0,
        requestShapeChangeReasons: [],
        latestContextManifestDigest: "c".repeat(64),
        latestContextManifestSources: ["system-authority", "user-input"],
        latestContextManifestMessages: 3,
        latestContextManifestContextMessages: 0,
        latestContextManifestProjectionTaggedMessages: 0,
        latestContextManifestToolDefinitions: 7,
        contextWindowTokens: "1000000",
        contextWindowMode: "SHARED",
        promptCacheMode: "AUTOMATIC_PREFIX",
        toolInputModes: ["JSON_SCHEMA"],
        estimatedCost: "0.00001",
        estimatedCostCurrency: "USD",
        estimatedCostComplete: true,
        estimatedPricingCatalogRevision: "catalog-v1",
        estimatedPricingSource: "https://example.com/pricing",
        estimatedPricingRateBand: "peak",
        estimatedPricingRatedAt: "2026-09-07T01:00:00Z",
        latestEstimatedCost: "0.00001",
        latestEstimatedCostCurrency: "USD",
        latestEstimatedCostComplete: true,
        latestEstimatedPricingCatalogRevision: "catalog-v1",
        latestEstimatedPricingSource: "https://example.com/pricing",
        latestEstimatedPricingRateBand: "peak",
        latestEstimatedPricingRatedAt: "2026-09-07T01:00:00Z",
        providerCallEvidenceLimit: 128,
        providerCallEvidenceOmitted: 0,
        providerCallEvidenceComplete: true,
        providerCallEvidence: [{
          call: 1,
          modelId: "deepseek-v4-flash",
          runId: "run_restored",
          turnId: "turn_restored",
          purpose: "task",
          outcome: "SETTLED",
          terminationKind: "COMPLETED",
          failureCode: "",
          emittedEvent: true,
          providerResponseObserved: true,
          cancellationRequested: false,
          normalized: true,
          inputTokens: "12",
          cacheReadInputTokens: "8",
          cacheWriteInputTokens: "0",
          outputTokens: "4",
          reasoningOutputTokens: "2",
          inputTokensReported: true,
          cacheReadInputTokensReported: true,
          cacheWriteInputTokensReported: false,
          outputTokensReported: true,
          reasoningOutputTokensReported: true,
          firstEventMillisReported: true,
          firstEventMillis: 82,
          completionMillis: 413,
          requestShape: "INITIAL",
          requestShapeChangeReasons: [],
          commonPrefixMessages: 0,
          requestMessages: 3,
          contextManifestDigest: "c".repeat(64),
          contextManifestSources: ["system-authority", "user-input"],
          contextManifestMessages: 3,
          contextManifestContextMessages: 0,
          contextManifestProjectionTaggedMessages: 0,
          contextManifestToolDefinitions: 7,
          estimatedCost: "0.00001",
          estimatedCostCurrency: "USD",
          estimatedCostComplete: true,
          estimatedPricingCatalogRevision: "catalog-v1",
          estimatedPricingSource: "https://example.com/pricing",
          estimatedPricingRateBand: "peak",
          estimatedPricingRatedAt: "2026-09-07T01:00:00Z",
          contextProjectionCount: 1,
          contextProjections: [{
            revision: "capacity-v1",
            status: "UNCHANGED",
            reason: "BELOW_HIGH_WATERMARK",
            inputMessages: 3,
            outputMessages: 3,
            projectedToolResults: 0,
            inputTokenEstimate: "120",
            outputTokenEstimate: "120",
            savedTokenEstimate: "0",
            inputSha256: "d".repeat(64),
            outputSha256: "d".repeat(64),
            sourceRefCount: 0,
            sourceRefsTruncated: false,
          }],
        }],
        auxiliaryProviderUsage: [{
          purpose: "session-title",
          status: "SETTLED",
          includedInRunTotals: false,
          modelId: "deepseek-v4-flash",
          providerCalls: 1,
          settledProviderCalls: 1,
          unsettledProviderCalls: 0,
          inputTokens: "120",
          cacheReadInputTokens: "80",
          cacheWriteInputTokens: "0",
          outputTokens: "8",
          reasoningOutputTokens: "0",
          inputTokensReported: true,
          cacheReadInputTokensReported: true,
          cacheWriteInputTokensReported: false,
          outputTokensReported: true,
          reasoningOutputTokensReported: false,
          terminationKind: "COMPLETED",
          failureCode: "",
          estimatedCost: "0.000136",
          estimatedCostCurrency: "USD",
          estimatedCostComplete: true,
          estimatedPricingCatalogRevision: "title-catalog-v1",
          estimatedPricingSource: "https://example.com/pricing",
          estimatedPricingRateBand: "off_peak",
          estimatedPricingRatedAt: "2026-09-07T04:00:00Z",
        }],
      },
      finalTextSha256: "a".repeat(64),
      finalTextCharacters: 16,
      finalTextChunks: 1,
      changeCount: 0,
      changeEvidenceTruncated: false,
      verification: {
        required: false,
        relation: "NONE",
        kind: "NONE",
        commandDigest: "",
        workspaceDigest: "",
        currentWorkspaceDigest: "b".repeat(64),
        scopeComplete: true,
        evidenceComplete: true,
        admitted: false,
        attempts: [],
      },
      execution: {
        workspaceAuthority: "WORKSPACE_WRITE",
        commandOccurrences: [],
        complete: true,
      },
      artifacts: [],
      approvalReceipts: [],
    };
  }

  test("validates restart-safe terminal evidence at the transcript snapshot", async () => {
    const data = retainedEvidenceData();
    const parsedUsage = parseTerminalUsageEvidence(data.usage);
    expect(parsedUsage).toMatchObject({
      pricingRateBand: "peak",
      pricingRatedAt: "2026-09-07T01:00:00Z",
    });
    expect(parsedUsage.providerCallEvidence).toEqual([expect.objectContaining({
      estimatedPricingRateBand: "peak",
      estimatedPricingRatedAt: "2026-09-07T01:00:00Z",
    })]);
    expect(parsedUsage.auxiliaryProviderUsage).toEqual([expect.objectContaining({
      purpose: "session-title",
      status: "SETTLED",
      includedInRunTotals: false,
      inputTokens: "120",
      outputTokens: "8",
      estimatedCost: "0.000136",
      estimatedPricingRateBand: "off_peak",
      estimatedPricingRatedAt: "2026-09-07T04:00:00Z",
    })]);
    for (const timestamp of ["2026-02-30T01:00:00Z", "2026-09-07 01:00:00Z"]) {
      for (const field of ["estimatedPricingRatedAt", "latestEstimatedPricingRatedAt"] as const) {
        const invalid = structuredClone(data.usage);
        invalid[field] = timestamp;
        expect(() => parseTerminalUsageEvidence(invalid)).toThrow("RFC 3339 UTC instant");
      }
      const invalidCallTime = structuredClone(data.usage);
      invalidCallTime.providerCallEvidence[0]!.estimatedPricingRatedAt = timestamp;
      expect(() => parseTerminalUsageEvidence(invalidCallTime)).toThrow("RFC 3339 UTC instant");
      const invalidAuxiliaryTime = structuredClone(data.usage);
      invalidAuxiliaryTime.auxiliaryProviderUsage[0]!.estimatedPricingRatedAt = timestamp;
      expect(() => parseTerminalUsageEvidence(invalidAuxiliaryTime)).toThrow("RFC 3339 UTC instant");
    }
    const missingRateTimestamp = structuredClone(data.usage);
    missingRateTimestamp.estimatedPricingRatedAt = "";
    expect(() => parseTerminalUsageEvidence(missingRateTimestamp)).toThrow(
      "Pricing rate band and occurrence time are internally inconsistent",
    );
    const invalidLatestRateTimestamp = structuredClone(data.usage);
    invalidLatestRateTimestamp.latestEstimatedPricingRateBand = "mixed";
    expect(() => parseTerminalUsageEvidence(invalidLatestRateTimestamp)).toThrow(
      "Pricing rate band and occurrence time are internally inconsistent",
    );
    const hiddenAuxiliaryCost = structuredClone(data.usage);
    hiddenAuxiliaryCost.auxiliaryProviderUsage[0]!.includedInRunTotals = true;
    expect(() => parseTerminalUsageEvidence(hiddenAuxiliaryCost)).toThrow(
      "Auxiliary Provider usage is internally inconsistent",
    );
    const missingOccurrenceLedger = structuredClone(data.usage) as Record<string, unknown>;
    delete missingOccurrenceLedger.providerCallEvidence;
    expect(() => parseTerminalUsageEvidence(
      missingOccurrenceLedger as Parameters<typeof parseTerminalUsageEvidence>[0],
    )).toThrow("Provider call evidence envelope is internally inconsistent");
    const missingPurpose = structuredClone(data.usage);
    const callWithoutPurpose = missingPurpose.providerCallEvidence[0];
    if (callWithoutPurpose === undefined) throw new Error("Fixture provider call is missing");
    delete (callWithoutPurpose as { purpose?: string }).purpose;
    expect(() => parseTerminalUsageEvidence(missingPurpose)).toThrow("purpose must be bounded non-empty text");
    const invalidPurpose = structuredClone(data.usage);
    const invalidCall = invalidPurpose.providerCallEvidence[0];
    if (invalidCall === undefined) throw new Error("Fixture provider call is missing");
    invalidCall.purpose = "";
    expect(() => parseTerminalUsageEvidence(invalidPurpose)).toThrow("purpose must be bounded non-empty text");
    const missingRetry = structuredClone(data.usage) as Record<string, unknown>;
    delete missingRetry.providerRetryAttempts;
    delete missingRetry.providerRetryBackoffMillis;
    delete missingRetry.providerRetryFailureCodes;
    expect(() => parseTerminalUsageEvidence(
      missingRetry as Parameters<typeof parseTerminalUsageEvidence>[0],
    )).toThrow("providerRetryAttempts must be a bounded non-negative integer");
    const inconsistentRetry = structuredClone(data.usage) as Record<string, unknown>;
    inconsistentRetry.providerRetryAttempts = 0;
    inconsistentRetry.providerRetryBackoffMillis = "500";
    inconsistentRetry.providerRetryFailureCodes = ["DEEPSEEK_HTTP_429"];
    expect(() => parseTerminalUsageEvidence(
      inconsistentRetry as Parameters<typeof parseTerminalUsageEvidence>[0],
    )).toThrow(
      "Provider retry evidence is internally inconsistent",
    );
    const cancelledRetry = structuredClone(data.usage) as Record<string, unknown>;
    cancelledRetry.providerRetryAttempts = 0;
    cancelledRetry.providerRetryScheduledAttempts = 1;
    cancelledRetry.providerRetryBackoffMillis = "500";
    cancelledRetry.providerRetryFailureCodes = ["DEEPSEEK_HTTP_429"];
    expect(parseTerminalUsageEvidence(cancelledRetry as Parameters<typeof parseTerminalUsageEvidence>[0]))
      .toMatchObject({ providerRetryAttempts: 0, providerRetryScheduledAttempts: 1 });
    cancelledRetry.providerRetryAttempts = 2;
    expect(() => parseTerminalUsageEvidence(cancelledRetry as Parameters<typeof parseTerminalUsageEvidence>[0]))
      .toThrow("Provider retry evidence is internally inconsistent");
    const incompatibleToolModes = structuredClone(data.usage) as Record<string, unknown>;
    incompatibleToolModes.toolInputModes = ["JSON_SCHEMA", "LARK_GRAMMAR"];
    expect(() => parseTerminalUsageEvidence(
      incompatibleToolModes as Parameters<typeof parseTerminalUsageEvidence>[0],
    )).toThrow("Provider tool input modes are internally inconsistent");
    const impossibleLatestTotal = structuredClone(data.usage);
    impossibleLatestTotal.latestInputTokens = "13";
    expect(() => parseTerminalUsageEvidence(impossibleLatestTotal)).toThrow(
      "Provider token usage evidence is internally inconsistent",
    );
    const impossibleAggregateCache = structuredClone(data.usage);
    impossibleAggregateCache.cacheReadInputTokens = "13";
    expect(() => parseTerminalUsageEvidence(impossibleAggregateCache)).toThrow(
      "Provider token usage evidence is internally inconsistent",
    );
    const impossibleLatestReasoning = structuredClone(data.usage);
    impossibleLatestReasoning.latestReasoningOutputTokens = "5";
    expect(() => parseTerminalUsageEvidence(impossibleLatestReasoning)).toThrow(
      "Provider token usage evidence is internally inconsistent",
    );
    const runLimits = {
      maxProviderTurns: "3", maxToolCalls: "7", maxInputTokens: "9223372036854775807",
      maxOutputTokens: "12345", maxOutputCharacters: "999999", maxDuration: "PT1M31S",
      maxCost: "1.2300", maxInputMessages: "333", maxInputCharacters: "8765432",
      usageEvidencePolicy: "BEST_EFFORT",
    };
    Object.assign(data, { runLimits });
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/run/evidence") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessionId: "session_restored",
            found: true,
            snapshotVersion: 4,
            beforeVersion: 5,
            items: [{
              sessionVersion: 4,
              runId: "run_restored",
              occurredAt: "2026-08-09T11:00:03Z",
              terminalType: "COMPLETED",
              data,
            }],
            hasMore: false,
            nextBeforeVersion: 0,
          },
        });
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-run-evidence-test",
    });
    await client.initialize();

    const result = await client.readSessionRunEvidence({
      sessionId: "session_restored",
      snapshotVersion: 4,
      beforeVersion: 0,
      maxItems: 16,
    });
    expect(result.items).toHaveLength(1);
    expect(result.items[0]?.data.status).toBe("ANSWERED");
    expect(result.items[0]?.data.runLimits).toEqual(runLimits);
    expect((result.items[0]?.data.usage as { settledProviderCalls?: number }).settledProviderCalls).toBe(1);
    expect((result.items[0]?.data.usage as { latestContextManifestDigest?: string })
      .latestContextManifestDigest).toBe("c".repeat(64));
    expect((result.items[0]?.data.usage as { latestCallTerminationKind?: string })
      .latestCallTerminationKind).toBe("COMPLETED");
    expect(result.items[0]?.data).toMatchObject({
      provider: "deepseek",
      model: "deepseek-v4-flash",
      reasoningEffort: "max",
      maxOutputTokens: 131_072,
      approvalPolicy: "REQUEST_APPROVAL",
      executionEnvironment: "LOCAL",
    });
    const providerCalls = (result.items[0]?.data.usage as {
      providerCallEvidence?: readonly { turnId: string; contextProjections: readonly unknown[] }[];
    }).providerCallEvidence;
    expect(providerCalls).toHaveLength(1);
    expect(providerCalls?.[0]?.turnId).toBe("turn_restored");
    expect(providerCalls?.[0]?.contextProjections).toHaveLength(1);
    await client.shutdown();
  });

  for (const method of ["session/open", "session/run/evidence"] as const) {
    test(`reads an existing empty Session snapshot through ${method}`, async () => {
      const sessionId = "session_empty";
      const evidence = {
        sessionId, found: true, snapshotVersion: 0, beforeVersion: 1,
        items: [], hasMore: false, nextBeforeVersion: 0,
      };
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") {
          respondInitialize(transport, request);
          return;
        }
        expect(request.method).toBe(method);
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: method === "session/run/evidence" ? evidence : {
            sessionId,
            transcript: {
              sessionId, found: true, snapshotVersion: 0, beforeSequence: 1,
              items: [], hasMore: false, nextBeforeSequence: 0,
            },
            inputs: { sessionId, items: [] },
            brief: {
              sessionId, revision: 0, objective: "", successCriteria: [],
              constraints: [], updatedAt: "",
            },
            criterionEvidence: { sessionId, briefRevision: 0, runId: "", criteria: [] },
            evidence,
          },
        });
      });
      const client = new LongoAppClient(transport, { clientVersion: "empty-session-test" });
      try {
        await client.initialize();
        if (method === "session/open") {
          const result = await client.openSession({
            sessionId, maxTranscriptItems: 1, maxEvidenceItems: 1,
          });
          expect(result.transcript).toMatchObject({
            found: true, snapshotVersion: 0, beforeSequence: 1, items: [],
          });
          expect(result.evidence).toEqual(evidence);
        } else {
          for (const [snapshotVersion, beforeVersion] of [[-1, 0], [0, 0], [0, 1]] as const) {
            expect(await client.readSessionRunEvidence({
              sessionId, snapshotVersion, beforeVersion, maxItems: 1,
            })).toEqual(evidence);
          }
        }
        expect(() => client.readSessionRunEvidence({
          sessionId, snapshotVersion: 0, beforeVersion: 2, maxItems: 1,
        })).toThrow("session/run/evidence requires a bounded initial or snapshot cursor");
      } finally {
        await client.close();
      }
    });
  }

  test("opens one strict first-screen Session projection at a shared snapshot", async () => {
    const methods: string[] = [];
    const transport = new MemoryTransport(async (request) => {
      methods.push(String(request.method));
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/open") {
        expect(request.params).toEqual({
          sessionId: "session_restored",
          maxTranscriptItems: 32,
          maxEvidenceItems: 8,
        });
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessionId: "session_restored",
            transcript: {
              sessionId: "session_restored",
              found: true,
              snapshotVersion: 4,
              beforeSequence: 5,
              items: [{
                sequence: 4,
                runId: "run_restored",
                messageId: "message_assistant",
                role: "ASSISTANT",
                content: "Ready for review",
                contentTruncated: false,
                unsafeCharactersReplaced: false,
                promptReferences: [],
                promptAttachments: [],
                structuredInputTruncated: false,
                toolCalls: [],
                toolCallsTruncated: false,
                inResponseTo: "",
                toolName: "",
                toolOutcome: "",
                toolErrorCode: "",
                createdAt: "2026-08-09T11:00:03Z",
              }],
              hasMore: false,
              nextBeforeSequence: 0,
            },
            inputs: { sessionId: "session_restored", items: [] },
            brief: {
              sessionId: "session_restored",
              revision: 0,
              objective: "",
              successCriteria: [],
              constraints: [],
              updatedAt: "",
            },
            criterionEvidence: {
              sessionId: "session_restored",
              briefRevision: 0,
              runId: "",
              criteria: [],
            },
            evidence: {
              sessionId: "session_restored",
              found: true,
              snapshotVersion: 4,
              beforeVersion: 5,
              items: [{ sessionVersion: 4, runId: "run_restored", occurredAt: "2026-08-09T11:00:03Z",
                terminalType: "COMPLETED", data: retainedEvidenceData() }],
              hasMore: false,
              nextBeforeVersion: 0,
            },
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-open-test",
    });
    await client.initialize();

    const result = await client.openSession({
      sessionId: "session_restored",
      maxTranscriptItems: 32,
      maxEvidenceItems: 8,
    });

    expect(result.transcript.snapshotVersion).toBe(4);
    expect(result.evidence.snapshotVersion).toBe(4);
    expect(result.transcript.items[0]?.content).toBe("Ready for review");
    expect(result.evidence.items[0]?.runId).toBe("run_restored");
    expect(result.criterionEvidence.runId).toBe("");
    expect(methods).toEqual(["initialize", "session/open"]);
    await client.close();
  });

  test("validates exact restart-safe Session Diff identity and cursors", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/run/diff") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessionId: "session_restored",
            sessionVersion: 4,
            runId: "run_restored",
            found: true,
            cursor: 0,
            entries: [{
              path: "VerifyISO.java",
              baselineDigest: "absent",
              digest: "a".repeat(64),
              additions: 1,
              deletions: 0,
              patchUri: "artifact://0123456789abcdef0123456789abcdef",
              patchDigest: "b".repeat(64),
              patchBytes: 42,
              patchAvailable: true,
              unavailableReasonCode: "",
              unavailableReason: "",
            }, {
              path: "src/Main.java",
              baselineDigest: "absent",
              digest: "c".repeat(64),
              additions: 1,
              deletions: 0,
              patchUri: "artifact://fedcba9876543210fedcba9876543210",
              patchDigest: "d".repeat(64),
              patchBytes: 42,
              patchAvailable: true,
              unavailableReasonCode: "",
              unavailableReason: "",
            }],
            nextCursor: -1,
            totalEntries: 2,
            truncated: false,
          },
        });
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-run-diff-test",
    });
    await client.initialize();

    const result = await client.readSessionRunDiff({
      sessionId: "session_restored",
      sessionVersion: 4,
      runId: "run_restored",
      cursor: 0,
      maxEntries: 16,
    });
    expect(result.found).toBe(true);
    expect(result.entries.map((entry) => entry.path)).toEqual([
      "VerifyISO.java",
      "src/Main.java",
    ]);
    await client.shutdown();
  });

  test("separates transcript display safety, role shape, and cursor rejection", async () => {
    const userItem = {
      sequence: 1,
      runId: "run_restored",
      messageId: "display-message",
      role: "USER",
      content: "safe A😀B",
      contentTruncated: false,
      unsafeCharactersReplaced: false,
      promptReferences: [],
      promptAttachments: [],
      structuredInputTruncated: false,
      toolCalls: [],
      toolCallsTruncated: false,
      inResponseTo: "",
      toolName: "",
      toolOutcome: "",
      toolErrorCode: "",
      createdAt: "2026-08-09T11:00:00Z",
    };
    const toolItem = {
      ...userItem,
      messageId: "private-tool-message",
      role: "TOOL",
      content: "",
      inResponseTo: "call_private",
      toolName: "read_file",
      toolOutcome: "SUCCEEDED",
    };
    const validResult = {
      sessionId: "session_restored",
      found: true,
      snapshotVersion: 4,
      beforeSequence: 5,
      items: [userItem],
      hasMore: false,
      nextBeforeSequence: 0,
    };
    const toolIdentityResult = (toolCallId: string) => ({
      ...validResult,
      items: [{
        ...userItem,
        role: "ASSISTANT",
        content: "",
        toolCalls: [{
          toolCallId, toolName: "read_file", argumentsJson: "{}", argumentsTruncated: false,
        }],
      }, { ...toolItem, sequence: 2, inResponseTo: toolCallId }],
    });
    const toolArgumentsResult = (argumentsJson: string, argumentsTruncated = false) => ({
      ...validResult,
      items: [{
        ...userItem,
        role: "ASSISTANT",
        content: "",
        toolCalls: [{
          toolCallId: "call_arguments", toolName: "read_file", argumentsJson, argumentsTruncated,
        }],
      }],
    });
    const fixtures = [
      ...[" \n{\"value\":1}\t ", "", " \t\n", "\u00a0", " ".repeat(16 * 1_024)]
        .map((argumentsJson) => ({ accepted: true, result: toolArgumentsResult(argumentsJson) })),
      { accepted: true, result: toolArgumentsResult("", true) },
      { accepted: false, result: toolArgumentsResult("{}", true) },
      { accepted: false, result: toolArgumentsResult("x".repeat(16 * 1_024 + 1)) },
      { accepted: false, result: toolArgumentsResult("界".repeat(5_462)) },
      ...[
        "call\nline", "call\ttab", "call\u0085c1", "call\u202Eformat",
        "call-\uD800", "call-\uD801", "call-\uDC00", "\u00a0", "call-😀", "x".repeat(160),
      ].map((toolCallId) => ({ accepted: true, result: toolIdentityResult(toolCallId) })),
      ...["", " call", "call ", "\tcall", "x".repeat(161)]
        .map((toolCallId) => ({ accepted: false, result: toolIdentityResult(toolCallId) })),
      {
      accepted: true,
      result: validResult,
    }, {
      accepted: true,
      result: {
        ...validResult,
        items: [{ ...userItem, content: "isolated-\uFFFD-surrogate" }],
      },
    }, {
      accepted: true,
      result: {
        ...validResult,
        items: [{ ...userItem, content: "safe 界😀\n\tcontent" }],
      },
    }, {
      accepted: true,
      result: { ...validResult, items: [toolItem] },
    }, {
      accepted: false,
      result: {
        ...validResult,
        items: [{ ...toolItem, content: "PRIVATE_TOOL_RESULT" }],
      },
    }, {
      accepted: false,
      result: { ...validResult, beforeSequence: 4, items: [] },
    }, {
      accepted: false,
      result: {
        ...validResult,
        items: [{ ...userItem, content: "unsafe-\u202E-content" }],
      },
    }, {
      accepted: false,
      result: {
        ...validResult,
        items: [{ ...userItem, content: "unsafe-\u2028-line-separator" }],
      },
    }, {
      accepted: false,
      result: {
        ...validResult,
        items: [{ ...userItem, content: "unsafe-\u2029-paragraph-separator" }],
      },
    }, {
      accepted: false,
      result: {
        ...validResult,
        items: [{ ...userItem, content: "isolated-\uD800-surrogate" }],
      },
    }];
    for (const fixture of fixtures) {
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") {
          respondInitialize(transport, request);
          return;
        }
        if (request.method === "session/transcript") {
          transport.send({
            jsonrpc: "2.0",
            id: request.id,
            result: fixture.result,
          });
          return;
        }
        throw new Error(`Unexpected fixture method: ${String(request.method)}`);
      });
      const client = new LongoAppClient(transport, {
        clientVersion: "session-transcript-validation-test",
      });
      try {
        await client.initialize();
        const result = client.readSessionTranscript({
          sessionId: "session_restored",
          snapshotVersion: -1,
          beforeSequence: 0,
          maxItems: 32,
        });
        if (fixture.accepted) {
          const actual: unknown = await result;
          expect(actual).toEqual(fixture.result);
        } else {
          await expect(result).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
        }
      } finally {
        await client.close();
      }
    }
  });

  for (const fixture of [
    { name: "Unicode", chunks: ["CompileFlow ", "\uD83D\uDE00"], digest: "109a327649b4f2c86600559e12c03b964885f5cef94d937e370a87e1bda3b94d" },
    { name: "question mark", chunks: ["?"], digest: "8a8de823d5ed3e12746a62ef169bcf372be0ca44f0a1236abc35df05d96928e1" },
    { name: "replacement character", chunks: ["\uFFFD"], digest: "83d544ccc223c057d2bf80d3f2a32982c32c3c0db8e2674820da5064783fb097" },
    { name: "lone high surrogate D800", chunks: ["\uD800"], digest: "9ec23d79a7430da182d3a7b64c4d53e69a0512b3f0288cbf9cedaca5ab0792d3" },
    { name: "lone high surrogate D801", chunks: ["\uD801"], digest: "df2fec7a8910ce9bb0c3ab7e3de0ad9c5d3a69297128440e2a3a9a17c61a144f" },
    { name: "lone low surrogate", chunks: ["\uDC00"], digest: "ff7a7ebda783f049b6bc1e4efdf72a2f377ddc4b741c868a0c0442ddce6d1f56" },
    { name: "mixed chunk domains", chunks: ["prefix ", "\uD800", " suffix ", "\uD83D\uDE00"], digest: "12e0e18bce133055c8e8329e03b72011611b115f6319c1525c6cd5805b0973db" },
  ]) {
    test("preserves exact final text digest for " + fixture.name, async () => {
      const text = fixture.chunks.join("");
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") {
          respondInitialize(transport, request);
          return;
        }
        if (request.method !== "run/start") {
          throw new Error("Unexpected fixture request");
        }
        const runId = "run_exact_final";
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runId,
            inputId: (request.params as Record<string, unknown>).inputId,
            outcome: "STARTED",
          },
        });
        transport.send(event("run/started", runId, 1, { state: "RUNNING" }, false));
        for (const [index, chunk] of fixture.chunks.entries()) {
          transport.send(event(
            "assistant/final-chunk", runId, index + 2, { index, text: chunk }, false,
          ));
        }
        transport.send(event("assistant/final", runId, fixture.chunks.length + 2, {
          characters: text.length, chunks: fixture.chunks.length, sha256: fixture.digest,
        }, true));
        transport.send(event("run/completed", runId, fixture.chunks.length + 3, {
          reasonCode: "code.completed",
          finalTextSha256: fixture.digest,
          finalTextCharacters: text.length,
          finalTextChunks: fixture.chunks.length,
        }, true));
      });
      const client = new LongoAppClient(transport, { clientVersion: "exact-final-test" });
      try {
        await client.initialize();
        const run = await client.startRun({
          prompt: plainPromptSubmission("Preserve the exact answer"),
          inputId: "msg_exact_answer",
          sessionId: "session_exact_answer",
          intent: "NORMAL",
          approvalPolicy: "REQUEST_APPROVAL",
          metadata: {},
        });
        const completed = await client.waitForTerminal(run.runId);
        expect(completed.finalText).toBe(text);
        expect(await client.waitForTerminal(run.runId)).toBe(completed);
        expect(client["terminalValues"].size).toBe(0);
        expect(client["terminalWaiters"].size).toBe(0);
      } finally {
        await client.close();
      }
    });
  }

  test("admits repeated verified runs without restarting the transport", async () => {
    let runNumber = 0;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "run/start") {
        runNumber++;
        const runId = `run_repeated_${runNumber}`;
        const finalText = `verified answer ${runNumber}`;
        const digest = sha256(finalText);
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runId,
            inputId: (request.params as Record<string, unknown>).inputId,
            outcome: "STARTED",
          },
        });
        transport.send(event("run/started", runId, 1, { state: "RUNNING" }, false));
        transport.send(event(
          "assistant/final-chunk",
          runId,
          2,
          { index: 0, text: finalText },
          false,
        ));
        transport.send(event(
          "assistant/final",
          runId,
          3,
          { characters: finalText.length, chunks: 1, sha256: digest },
          true,
        ));
        transport.send(event(
          "run/completed",
          runId,
          4,
          {
            reasonCode: "code.completed",
            finalTextSha256: digest,
            finalTextCharacters: finalText.length,
            finalTextChunks: 1,
          },
          true,
        ));
        return;
      }
      if (request.method === "runtime/shutdown") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: { accepted: true },
        });
        transport.endOutput();
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "repeated-runs-test",
    });
    await client.initialize();

    const first = await client.startRun({
      prompt: plainPromptSubmission("first task"),
      inputId: "msg_repeated_first",
      sessionId: "session-repeated",
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: {},
    });
    expect((await client.waitForTerminal(first.runId)).finalText)
      .toBe("verified answer 1");

    const second = await client.startRun({
      prompt: plainPromptSubmission("second task"),
      inputId: "msg_repeated_second",
      sessionId: "session-repeated",
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: {},
    });
    expect(second.runId).not.toBe(first.runId);
    expect((await client.waitForTerminal(second.runId)).finalText)
      .toBe("verified answer 2");
    expect(runNumber).toBe(2);
    await client.shutdown();
  });

  test("reconciles an already-committed task without creating a live run", async () => {
    let starts = 0;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "run/start") {
        starts++;
        const inputId = (request.params as Record<string, unknown>).inputId;
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runId: "run_committed_history",
            inputId,
            outcome: "ALREADY_COMMITTED",
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "committed-task-reconciliation-test",
    });
    await client.initialize();
    const request = {
      prompt: plainPromptSubmission("exact committed task"),
      inputId: "msg_committed_task",
      sessionId: "session_committed_task",
      intent: "NORMAL" as const,
      approvalPolicy: "REQUEST_APPROVAL" as const,
      metadata: {},
    };

    expect(await client.startRun(request)).toEqual({
      runId: "run_committed_history",
      inputId: request.inputId,
      outcome: "ALREADY_COMMITTED",
    });
    // A reconciled historical occurrence is not a live lifecycle. An exact
    // transport retry must therefore remain admissible without a terminal event.
    expect(await client.startRun(request)).toEqual({
      runId: "run_committed_history",
      inputId: request.inputId,
      outcome: "ALREADY_COMMITTED",
    });
    expect(starts).toBe(2);
  });

  test("fails closed when task reconciliation returns another input identity", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "run/start") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runId: "run_wrong_task_identity",
            inputId: "msg_different_task",
            outcome: "ALREADY_COMMITTED",
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "task-identity-mismatch-test",
    });
    await client.initialize();

    await expect(client.startRun({
      prompt: plainPromptSubmission("task whose identity must be preserved"),
      inputId: "msg_expected_task",
      sessionId: "session_expected_task",
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: {},
    })).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
  });

  test("fails closed when a Runtime reuses a run identity", async () => {
    let starts = 0;
    const runId = "run_must_be_unique";
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "run/start") {
        starts++;
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runId,
            inputId: (request.params as Record<string, unknown>).inputId,
            outcome: "STARTED",
          },
        });
        if (starts === 1) {
          transport.send(event("run/started", runId, 1, { state: "RUNNING" }, false));
          transport.send(event(
            "run/failed",
            runId,
            2,
            { reasonCode: "code.change-required" },
            true,
          ));
        }
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "duplicate-run-test",
    });
    await client.initialize();
    const first = await client.startRun({ prompt: plainPromptSubmission("first"), inputId: "msg_duplicate_first", sessionId: "", intent: "NORMAL", approvalPolicy: "REQUEST_APPROVAL", metadata: {} });
    await client.waitForTerminal(first.runId);

    await expect(client.startRun({ prompt: plainPromptSubmission("second"), inputId: "msg_duplicate_second", sessionId: "", intent: "NORMAL", approvalPolicy: "REQUEST_APPROVAL", metadata: {} }))
      .rejects.toMatchObject({ reasonCode: "client.result-invalid" });
  });

  test("fails closed on malformed session-list ordering", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessions: [{
              sessionId: "session_older",
              title: "Older",
              updatedAt: "2026-08-09T10:00:00Z",
              messageCount: 2,
              provider: "deepseek",
              model: "deepseek-v4-pro",
              reasoningEffort: "max",
              maxOutputTokens: 131_072,
              completion: "COMPLETED",
              continuation: "NORMAL",
              forkedFromSessionId: "",
              forkedFromVersion: 0,
              taskOutcome: "CHANGES_READY",
              executionEnvironment: "LOCAL",
            }, {
              sessionId: "session_newer",
              title: "Newer",
              updatedAt: "2026-08-09T11:00:00Z",
              messageCount: 4,
              provider: "deepseek",
              model: "deepseek-v4-pro",
              reasoningEffort: "max",
              maxOutputTokens: 131_072,
              completion: "COMPLETED",
              continuation: "NORMAL",
              forkedFromSessionId: "",
              forkedFromVersion: 0,
              taskOutcome: "CHANGES_READY",
              executionEnvironment: "LOCAL",
            }],
            nextCursor: "",
            totalSessions: 2,
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-list-invalid-test",
    });
    await client.initialize();

    await expect(client.listSessions({ limit: 2, archived: false, cursor: "" })).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });

  test("fails closed on an unsafe persisted session model profile", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessions: [{
              sessionId: "session_unsafe_profile",
              title: "Safe title",
              updatedAt: "2026-08-09T11:00:00Z",
              messageCount: 2,
              provider: "deepseek",
              model: "unsafe\u202Emodel",
              reasoningEffort: "max",
              maxOutputTokens: 131_072,
              completion: "COMPLETED",
              continuation: "NORMAL",
              forkedFromSessionId: "",
              forkedFromVersion: 0,
              taskOutcome: "CHANGES_READY",
              executionEnvironment: "LOCAL",
            }],
            nextCursor: "",
            totalSessions: 1,
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-profile-invalid-test",
    });
    await client.initialize();

    await expect(client.listSessions({ limit: 1, archived: false, cursor: "" })).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });

  test("fails closed on an unknown Session completion fact", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessions: [{
              sessionId: "session_unknown_completion",
              title: "Interrupted task",
              updatedAt: "2026-08-09T11:00:00Z",
              messageCount: 1,
              provider: "deepseek",
              model: "deepseek-v4-pro",
              reasoningEffort: "max",
              maxOutputTokens: 131_072,
              completion: "ACTIVE",
              continuation: "NORMAL",
              forkedFromSessionId: "",
              forkedFromVersion: 0,
              taskOutcome: "CHANGES_READY",
              executionEnvironment: "LOCAL",
            }],
            nextCursor: "",
            totalSessions: 1,
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-completion-invalid-test",
    });
    await client.initialize();

    await expect(client.listSessions({ limit: 1, archived: false, cursor: "" })).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });

  test("fails closed on an unknown Session continuation fact", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessions: [{
              sessionId: "session_unknown_continuation",
              title: "Interrupted task",
              updatedAt: "2026-08-09T11:00:00Z",
              messageCount: 1,
              provider: "deepseek",
              model: "deepseek-v4-pro",
              reasoningEffort: "max",
              maxOutputTokens: 131_072,
              completion: "INCOMPLETE",
              continuation: "RETRY",
              forkedFromSessionId: "",
              forkedFromVersion: 0,
              taskOutcome: "CHANGES_READY",
              executionEnvironment: "LOCAL",
            }],
            nextCursor: "",
            totalSessions: 1,
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-continuation-invalid-test",
    });
    await client.initialize();

    await expect(client.listSessions({ limit: 1, archived: false, cursor: "" })).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });

  test("fails closed when Session completion and continuation contradict", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "session/list") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            sessions: [{
              sessionId: "session_contradictory_continuation",
              title: "Completed task",
              updatedAt: "2026-08-09T11:00:00Z",
              messageCount: 2,
              provider: "deepseek",
              model: "deepseek-v4-pro",
              reasoningEffort: "max",
              maxOutputTokens: 131_072,
              completion: "COMPLETED",
              continuation: "RECOVERY_REQUIRED",
              forkedFromSessionId: "",
              forkedFromVersion: 0,
              taskOutcome: "INCOMPLETE",
              executionEnvironment: "LOCAL",
            }],
            nextCursor: "",
            totalSessions: 1,
          },
        });
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "session-continuation-contradiction-test",
    });
    await client.initialize();

    await expect(client.listSessions({ limit: 1, archived: false, cursor: "" })).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });

  test("fails closed on a non-contiguous run event sequence", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method !== "initialize") {
        throw new Error("Only initialize is expected");
      }
      transport.send({
        jsonrpc: "2.0",
        id: request.id,
        result: {
          protocolVersion: "2",
          runtimeVersion: "fixture-runtime",
          lifecycle: "multi-task-process",
      retainedRunIds: [],
          negotiated: capabilities(),
          capabilities: {
            ...capabilities(),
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
            planRuns: true,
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
          productHost: productHost(),
        },
      });
      transport.send(event("initialized", "", 1, {}, true));
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "sequence-test",
    });
    await client.initialize();
    transport.send(event("run/started", "run_gap", 2, {}, false));
    await expect(client.waitUntilClosed()).rejects.toMatchObject({
      reasonCode: "client.event-sequence-invalid",
    });
  });

  test("deduplicates an exact replay of an already accepted run event", async () => {
    const runId = "run_exact_replay";
    const startedEvent = event("run/started", runId, 1, { state: "RUNNING" }, false);
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "run/start") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runId,
            inputId: (request.params as Record<string, unknown>).inputId,
            outcome: "STARTED",
          },
        });
        transport.send(startedEvent);
        transport.send(structuredClone(startedEvent));
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "exact-event-replay-test",
    });
    await client.initialize();
    const observed: AppEvent[] = [];
    client.onEvent((value) => observed.push(value));

    await client.startRun({
      prompt: plainPromptSubmission("test exact replay"),
      inputId: "msg_exact_replay",
      sessionId: "session_exact_replay",
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: {},
    });
    await new Promise((resolve) => setTimeout(resolve, 0));

    expect(observed.filter((value) => value.runId === runId)).toHaveLength(1);
    await client.close();
  });

  test("keeps a bounded replay window without limiting a long streamed run", async () => {
    const runId = "run_long_stream";
    const finalSequence = 10_020;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
        return;
      }
      if (request.method === "run/start") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runId,
            inputId: (request.params as Record<string, unknown>).inputId,
            outcome: "STARTED",
          },
        });
        transport.send(event("run/started", runId, 1, { state: "RUNNING" }, false));
        transport.send(event("assistant/start", runId, 2, {}, false));
        for (let sequence = 3; sequence <= finalSequence; sequence++) {
          transport.send(event("assistant/delta", runId, sequence, { text: "x" }, false));
        }
        return;
      }
      throw new Error(`Unexpected fixture method: ${String(request.method)}`);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "long-stream-replay-window-test",
    });
    await client.initialize();
    let observedSequence = 0;
    const observedFinal = new Promise<void>((resolve) => {
      client.onEvent((value) => {
        observedSequence = value.sequence;
        if (value.runId === runId && value.sequence === finalSequence) resolve();
      });
    });

    await client.startRun({
      prompt: plainPromptSubmission("stream a long response"),
      inputId: "msg_long_stream",
      sessionId: "session_long_stream",
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: {},
    });
    await observedFinal;

    expect(observedSequence).toBe(finalSequence);
    await client.close();
  });

  test("fails closed on internally inconsistent terminal usage", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "run/start") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runId: "run_bad_usage",
            inputId: (request.params as Record<string, unknown>).inputId,
            outcome: "STARTED",
          },
        });
        transport.send(event(
          "run/started",
          "run_bad_usage",
          1,
          { state: "RUNNING" },
          false,
        ));
        transport.send(event(
          "run/completed",
          "run_bad_usage",
          2,
          {
            usage: {
              inputTokens: "1",
              outputTokens: "2",
              cost: "0.03",
              inputTokensReported: true,
              outputTokensReported: true,
              costReported: false,
              complete: true,
            },
          },
          true,
        ));
      }
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "terminal-usage-test",
    });
    await client.initialize();
    const started = await client.startRun({
      prompt: plainPromptSubmission("verify terminal usage"),
      inputId: "msg_bad_usage",
      sessionId: "",
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: {},
    });
    await expect(client.waitForTerminal(started.runId)).rejects.toMatchObject({
      reasonCode: "client.terminal-usage-invalid",
    });
  });

  test("supervises an exact-argv child process without a shell", async () => {
    const transport = spawnAppServer({
      command: process.execPath,
      args: [
        "-e",
        "process.stdin.once('data', c => process.stdout.write(c));",
      ],
      gracefulExitMilliseconds: 5_000,
    });
    let bodyFailed = false;
    try {
      const frames = decodeJsonLines(transport.readable);
      await transport.write(ENCODER.encode("{\"ok\":true}\n"));
      const echoed = await frames.next();
      expect(echoed.done).toBeFalse();
      expect(parseJsonFrame(echoed.value!)).toEqual({ ok: true });
      const exit = await transport.close();
      expect(exit.code).toBe(0);
      expect(exit.signal).toBeNull();
    } catch (failure) {
      bodyFailed = true;
      throw failure;
    } finally {
      if (bodyFailed) await transport.close().catch(() => undefined);
      else await transport.close();
    }
  });

  test("consumes the Java-generated cross-language golden corpus", async () => {
    expect(GOLDEN.protocolVersion).toBe("2");
    expect(GOLDEN.maxFrameBytes).toBe(1_048_576);
    expect(GOLDEN.errorReasons).toEqual([...APP_ERROR_REASONS]);

    const notificationBytes = ENCODER.encode(
      `${GOLDEN.frames.validUnicodeNotification}\r\n`,
    );
    async function* fragmented(): AsyncGenerator<Uint8Array> {
      for (let index = 0; index < notificationBytes.length; index++) {
        yield notificationBytes.slice(index, index + 1);
      }
    }
    const frames: unknown[] = [];
    for await (const frame of decodeJsonLines(fragmented())) {
      frames.push(parseJsonFrame(frame));
    }
    expect(frames).toHaveLength(1);
    expect(frames[0]).toMatchObject({
      method: "run/event",
      params: { data: { text: "A😀B" } },
    });

    const approvalNotification = parseJsonFrame(ENCODER.encode(
      GOLDEN.frames.validApprovalNotification,
    )) as { readonly method: string; readonly params: AppEvent };
    expect(approvalNotification.method).toBe("run/event");
    expect(parseApprovalEvidence(approvalNotification.params)).toMatchObject({
      approvalId: "approval-golden",
      toolName: "write_file",
      argumentsJson: '{"path":"src/Main.java"}',
      digestVerified: true,
      effect: "WRITE · PT30S",
      summary: "write_file · 1 file",
      targets: ["src/Main.java"],
      presentation: {
        kind: "apply-patch",
        affectedFiles: 1,
        testFiles: 0,
        hiddenFiles: 0,
      },
    });

    const freeformPatch = "*** Begin Patch\n"
      + "*** Update File: src/Main.java\n"
      + "@@\n"
      + "-old\n"
      + "+new\n"
      + "*** Add File: src/test/MainTest.java\n"
      + "+test\n"
      + "*** End Patch\n";
    const freeformDigest = createHash("sha256").update(freeformPatch, "utf8").digest("hex");
    const freeform = {
      ...eventParams("approval/requested", "run-freeform", 1, {
      approvalId: "approval-freeform",
      policy: "workspace-write",
      expiresAt: "2026-08-15T08:10:00Z",
      representable: true,
      call: {
        callId: "call-freeform",
        toolName: "apply_patch",
        argumentsJson: freeformPatch,
        argumentsSha256: freeformDigest,
      },
      tool: {
        name: "apply_patch",
        description: "Apply a canonical patch",
        effect: { kind: "WRITE", timeout: "PT30S" },
      },
      }, true),
      toolCallId: "call-freeform",
    } as AppEvent;
    expect(parseApprovalEvidence(freeform)).toMatchObject({
      toolName: "apply_patch",
      argumentsJson: freeformPatch,
      argumentsBytes: new TextEncoder().encode(freeformPatch).length,
      summary: "apply_patch · 2 files",
      targets: ["src/Main.java", "src/test/MainTest.java"],
      presentation: {
        kind: "apply-patch",
        affectedFiles: 2,
        testFiles: 1,
        hiddenFiles: 0,
      },
    });

    const moved = JSON.stringify({ files: [
      { path: "src/Main.java", operation: "move", destination: "src/test/MainTest.java" },
      { path: "src/Main.java", operation: "create" },
    ] });
    const moveEvent = JSON.parse(JSON.stringify(freeform).replace(JSON.stringify(freeformPatch), JSON.stringify(moved))
      .replace(freeformDigest, createHash("sha256").update(moved).digest("hex"))) as AppEvent;
    expect(parseApprovalEvidence(moveEvent)).toMatchObject({
      targets: ["src/Main.java", "src/test/MainTest.java"],
      presentation: { kind: "apply-patch", affectedFiles: 2, testFiles: 1, hiddenFiles: 0 },
    });

    const unsafePatch = freeformPatch.replace("src/Main.java", "/etc/hosts");
    const unsafePatchDigest = createHash("sha256").update(unsafePatch, "utf8").digest("hex");
    const unsafe = {
      ...eventParams("approval/requested", "run-freeform-unsafe", 1, {
        approvalId: "approval-freeform-unsafe",
        policy: "workspace-write",
        expiresAt: "2026-08-15T08:10:00Z",
        representable: true,
        call: {
          callId: "call-freeform-unsafe",
          toolName: "apply_patch",
          argumentsJson: unsafePatch,
          argumentsSha256: unsafePatchDigest,
        },
        tool: {
          name: "apply_patch",
          description: "Apply a canonical patch",
          effect: { kind: "WRITE", timeout: "PT30S" },
        },
      }, true),
      toolCallId: "call-freeform-unsafe",
    } as AppEvent;
    expect(parseApprovalEvidence(unsafe)?.presentation).toMatchObject({
      kind: "generic",
      affectedFiles: 0,
      testFiles: 0,
      hiddenFiles: 0,
    });

    const unsafeJson = {
      ...eventParams("approval/requested", "run-json-unsafe", 1, {
        approvalId: "approval-json-unsafe",
        policy: "workspace-write",
        expiresAt: "2026-08-15T08:10:00Z",
        representable: true,
        call: {
          callId: "call-json-unsafe",
          toolName: "edit_file",
          argumentsJson: JSON.stringify({
            path: ".git/config",
            oldText: "old",
            newText: "new",
          }),
          argumentsSha256: createHash("sha256")
            .update(JSON.stringify({ path: ".git/config", oldText: "old", newText: "new" }), "utf8")
            .digest("hex"),
        },
        tool: {
          name: "edit_file",
          description: "Edit one file",
          effect: { kind: "WRITE", timeout: "PT30S" },
        },
      }, true),
      toolCallId: "call-json-unsafe",
    } as AppEvent;
    expect(parseApprovalEvidence(unsafeJson)?.presentation).toMatchObject({
      kind: "generic",
      affectedFiles: 0,
    });

    expect(() => parseJsonFrame(ENCODER.encode(
      GOLDEN.frames.duplicateKeyRequest,
    ))).toThrow(expect.objectContaining({
      reasonCode: "client.frame-duplicate-key",
    }));
    expect(() => parseJsonFrame(Uint8Array.from(Buffer.from(
      GOLDEN.frames.invalidUtf8Base64,
      "base64",
    )))).toThrow(expect.objectContaining({
      reasonCode: "client.frame-invalid-utf8",
    }));

    async function* oversized(): AsyncGenerator<Uint8Array> {
      yield new Uint8Array(GOLDEN.maxFrameBytes + 1).fill(0x61);
      yield Uint8Array.of(0x0a);
    }
    await expect(async () => {
      for await (const ignored of decodeJsonLines(
        oversized(),
        GOLDEN.maxFrameBytes,
      )) {
        void ignored;
      }
    }).toThrow(expect.objectContaining({
      reasonCode: "client.frame-too-large",
    }));

    const unknownTransport = new MemoryTransport(async () => {});
    const unknownClient = new LongoAppClient(unknownTransport, {
      clientVersion: "golden-unknown-envelope",
    });
    unknownTransport.sendRaw(GOLDEN.frames.unknownServerEnvelope);
    await expect(unknownClient.waitUntilClosed()).rejects.toMatchObject({
      reasonCode: "client.envelope-fields-invalid",
    });

    for (const error of GOLDEN.errorFrames) {
      const transport = new MemoryTransport(async (request) => {
        const frame = JSON.parse(error.frame) as Record<string, unknown>;
        frame.id = request.id;
        transport.send(frame);
      });
      const client = new LongoAppClient(transport, {
        clientVersion: `golden-${error.reasonCode}`,
      });
      await expect(client.initialize()).rejects.toMatchObject({
        reasonCode: error.reasonCode,
      });
    }
  });

  test("reports a crashed child and drains its diagnostics", async () => {
    let diagnostics = "";
    const transport = spawnAppServer({
      command: process.execPath,
      args: [
        "-e",
        "process.stderr.write('golden crash'); process.exit(23);",
      ],
      onDiagnostic: (chunk) => {
        diagnostics += chunk;
      },
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "crash-supervision-test",
    });
    await expect(client.waitUntilClosed()).rejects.toMatchObject({
      name: "AppTransportClosed",
    });
    const exit = await transport.exit;
    expect(exit).toEqual({ code: 23, signal: null });
    expect(diagnostics).toBe("golden crash");
  });

  test("force-terminates a child when the host stops reading", async () => {
    const transport = spawnAppServer({
      command: process.execPath,
      args: [
        "-e",
        [
          "process.on('SIGTERM', () => {});",
          "const chunk = Buffer.alloc(1024 * 1024, 120);",
          "function flood() {",
          "  while (process.stdout.write(chunk)) {}",
          "  process.stdout.once('drain', flood);",
          "}",
          "flood();",
          "setInterval(() => {}, 1000);",
        ].join("\n"),
      ],
      gracefulExitMilliseconds: 25,
    });
    await new Promise((resolve) => setTimeout(resolve, 50));
    const exit = await transport.close();
    expect(exit.code).toBeNull();
    expect(exit.signal).not.toBeNull();
    expect(["SIGTERM", "SIGKILL"]).toContain(exit.signal as string);
  }, 5_000);

  test("keeps local serialization rejection outside the pending ledger", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "run/start") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runId: "run_after_local_rejection",
            inputId: (request.params as Record<string, unknown>).inputId,
            outcome: "STARTED",
          },
        });
        transport.send(event(
          "run/started",
          "run_after_local_rejection",
          1,
          { state: "RUNNING" },
          false,
        ));
      }
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "local-rejection-test",
    });
    await client.initialize();
    const circular: Record<string, unknown> = {};
    circular.self = circular;
    await expect(client.request("run/start", circular as never)).rejects
      .toMatchObject({ reasonCode: "client.request-not-json" });
    await expect(client.startRun({
      prompt: plainPromptSubmission("x".repeat(1_048_576)),
      inputId: "msg_oversized_prompt",
      sessionId: "",
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: {},
    })).rejects.toMatchObject({ reasonCode: "client.params-invalid" });
    const started = await client.startRun({
      prompt: plainPromptSubmission("valid after three local rejections"),
      inputId: "msg_valid_after_rejections",
      sessionId: "",
      intent: "NORMAL",
      approvalPolicy: "REQUEST_APPROVAL",
      metadata: {},
    });
    expect(started.runId).toBe("run_after_local_rejection");
    await client.close();
  });

  test("fails closed when initialized precedes its response", async () => {
    const transport = new MemoryTransport(async (request) => {
      respondInitialize(transport, request, true);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "initialize-causality-test",
    });
    await expect(client.initialize()).rejects.toMatchObject({
      reasonCode: "client.initialized-order-invalid",
    });
  });

  test("fails closed on untrusted model pricing catalog facts", async () => {
    const valid = productHost();
    const invalidHost = {
      ...valid,
      modelProfiles: valid.modelProfiles.map((profile, index) => index === 0 ? {
        ...profile,
        pricing: { ...profile.pricing, source: "http://pricing.example.invalid" },
      } : profile),
    };
    const transport = new MemoryTransport(async (request) => {
      respondInitialize(transport, request, false, true, true, true, invalidHost);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "model-catalog-validation-test",
    });
    await expect(client.initialize()).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });

  test("fails closed on an unknown model pricing mode", async () => {
    const valid = productHost();
    const invalidHost = {
      ...valid,
      modelProfiles: valid.modelProfiles.map((profile, index) => index === 0 ? {
        ...profile,
        pricing: { ...profile.pricing, rateMode: "DYNAMIC" },
      } : profile),
    };
    const transport = new MemoryTransport(async (request) => {
      respondInitialize(transport, request, false, true, true, true, invalidHost);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "model-pricing-mode-validation-test",
    });
    await expect(client.initialize()).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });

  test("accepts the Product Host's bounded model profile catalog", async () => {
    const profiles = Array.from({ length: 33 }, (_, index) => modelProfile(
      `profile-${index}`,
      `model-${index}`,
      "0.14",
      "0.0028",
      "0.28",
    ));
    const validHost = {
      ...productHost(),
      model: profiles[0]!.model,
      defaultModelProfileId: profiles[0]!.profileId,
      modelProfiles: profiles,
    };
    const transport = new MemoryTransport(async (request) => {
      respondInitialize(transport, request, false, true, true, true, validHost);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "bounded-model-catalog-test",
    });

    const initialized = await client.initialize();
    expect(initialized.result.productHost.modelProfiles).toHaveLength(33);
    expect(initialized.result.productHost.defaultModelProfileId).toBe("profile-0");
    await client.close();
  });

  test("fails closed when a model profile catalog exceeds the Product Host bound", async () => {
    const profiles = Array.from({ length: 97 }, (_, index) => modelProfile(
      `profile-${index}`,
      `model-${index}`,
      "0.14",
      "0.0028",
      "0.28",
    ));
    const invalidHost = {
      ...productHost(),
      model: profiles[0]!.model,
      defaultModelProfileId: profiles[0]!.profileId,
      modelProfiles: profiles,
    };
    const transport = new MemoryTransport(async (request) => {
      respondInitialize(transport, request, false, true, true, true, invalidHost);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "oversized-model-catalog-test",
    });

    await expect(client.initialize()).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });

  test("fails closed when a model catalog omits text input", async () => {
    const valid = productHost();
    const invalidHost = {
      ...valid,
      modelProfiles: valid.modelProfiles.map((profile, index) => index === 0 ? {
        ...profile,
        capabilities: { ...profile.capabilities, inputModalities: ["IMAGE"] },
      } : profile),
    };
    const transport = new MemoryTransport(async (request) => {
      respondInitialize(transport, request, false, true, true, true, invalidHost);
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "model-modality-validation-test",
    });
    await expect(client.initialize()).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });

  test("fails closed on an inconsistent artifact page", async () => {
    const uri = "artifact://0123456789abcdef0123456789abcdef";
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "artifact/read") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            uri,
            digest: "a".repeat(64),
            totalBytes: 1,
            offset: 0,
            encoding: "base64",
            data: "",
            endOfArtifact: false,
          },
        });
      }
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "artifact-validation-test",
    });
    await client.initialize();
    await expect(client.readArtifact({ uri, offset: 0, maxBytes: 32 }))
      .rejects.toMatchObject({ reasonCode: "client.result-invalid" });
    await expect(client.waitUntilClosed()).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });

  test("fails closed on an inconsistent workspace-diff cursor", async () => {
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") {
        respondInitialize(transport, request);
      } else if (request.method === "workspace/diff") {
        transport.send({
          jsonrpc: "2.0",
          id: request.id,
          result: {
            runId: "run_diff",
            cursor: 0,
            entries: [{
              path: "A.java",
              baselineDigest: "a".repeat(64),
              digest: "absent",
              additions: -1,
              deletions: -1,
              patchUri: "",
              patchDigest: "",
              patchBytes: 0,
              patchAvailable: false,
              unavailableReasonCode: "code.diff-unavailable",
              unavailableReason: "fixture has no retained patch",
            }],
            nextCursor: 9,
            totalEntries: 2,
            truncated: false,
          },
        });
      }
    });
    const client = new LongoAppClient(transport, {
      clientVersion: "diff-validation-test",
    });
    await client.initialize();
    await expect(client.readWorkspaceDiff({
      runId: "run_diff",
      cursor: 0,
      maxEntries: 16,
    })).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
    await expect(client.waitUntilClosed()).rejects.toMatchObject({
      reasonCode: "client.result-invalid",
    });
  });
});

interface GoldenCorpus {
  readonly protocolVersion: string;
  readonly maxFrameBytes: number;
  readonly errorReasons: readonly string[];
  readonly frames: {
    readonly validUnicodeNotification: string;
    readonly validApprovalNotification: string;
    readonly duplicateKeyRequest: string;
    readonly invalidUtf8Base64: string;
    readonly unknownServerEnvelope: string;
  };
  readonly errorFrames: readonly {
    readonly reasonCode: string;
    readonly frame: string;
  }[];
}

describe("terminal waits after transport settlement", () => {
  for (const ending of ["close", "eof", "protocol-failure"] as const) {
    for (const completed of [false, true]) {
      test(`settles late terminal wait after ${ending} (completed=${completed})`, async () => {
        const firstTransport = new MemoryTransport(async (request) => {
          respondInitialize(firstTransport, request);
        });
        const first = new LongoAppClient(firstTransport, { clientVersion: "late-terminal-test" });
        const initialized = (await first.initialize()).result;
        await first.close();

        const runId = `reattached-${ending}-${completed}`;
        const sessionId = "session-late-terminal";
        const events = [eventParams("run/started", runId, 1, { state: "RUNNING" }, false)];
        if (completed) events.push(eventParams("run/completed", runId, 2, { status: "ANSWERED" }, true));
        const lifecycle = completed ? "TERMINAL" : "RUNNING";
        const transport = new MemoryTransport(async (request) => {
          if (request.method === "runtime/list") {
            transport.send({ jsonrpc: "2.0", id: request.id, result: {
              runs: [{ sessionId, runId, lifecycle }],
            } });
          } else if (request.method === "runtime/snapshot") {
            transport.send({ jsonrpc: "2.0", id: request.id, result: {
              lifecycle, sessionId, runId, snapshotSequence: events.length,
              cursor: 0, events, nextCursor: -1, totalEvents: events.length, complete: true,
            } });
          } else throw new Error(`Unexpected fixture request ${String(request.method)}`);
        });
        const client = new LongoAppClient(transport, { clientVersion: "late-terminal-test" });
        client.resumeInitialization(initialized);
        await client.reattachRuntime();

        let originalFailure: unknown;
        if (ending === "close") {
          await client.close();
        } else {
          if (ending === "eof") transport.endOutput();
          else transport.send({ jsonrpc: "2.0", method: "invalid-notification", params: {} });
          originalFailure = await client.waitUntilClosed().then(
            () => undefined,
            (cause: unknown) => cause,
          );
          expect(originalFailure).toBeInstanceOf(Error);
        }

        // A restored active Run has never had a terminal waiter. Once the transport
        // settles, a later recovery action must settle too, without awaiting new events.
        const outcome = await Promise.race([
          client.waitForTerminal(runId).then(
            (value) => ({ kind: "resolved" as const, value }),
            (error: unknown) => ({ kind: "rejected" as const, error }),
          ),
          Bun.sleep(100).then(() => ({ kind: "pending" as const })),
        ]);
        if (completed) {
          expect(outcome.kind).toBe("resolved");
          if (outcome.kind === "resolved") {
            const expected = events[1];
            if (expected === undefined) throw new Error("Completed fixture requires its terminal event");
            expect(outcome.value.event).toEqual(expected);
          }
        } else {
          expect(outcome.kind).toBe("rejected");
          if (outcome.kind === "rejected") {
            if (ending === "close") expect(outcome.error).toMatchObject({ name: "AppTransportClosed" });
            else expect(outcome.error).toBe(originalFailure);
          }
        }
        await client.close();
      });
    }
  }
});

describe("protocol recovery and settlement regressions", () => {
  for (const beforeInitialized of [true, false]) {
    test(`fresh authority adopts retained Run before live events (early=${beforeInitialized})`, async () => {
      const runId = "recovered-new-authority";
      const started = eventParams("run/started", runId, 1, { state: "RUNNING" }, false);
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") {
          const send = transport.send.bind(transport);
          transport.send = (value: unknown) => {
            const frame = value as { result?: Record<string, unknown>; method?: string };
            if (frame.result) frame.result.retainedRunIds = [runId];
            if (frame.method && beforeInitialized) send({ jsonrpc: "2.0", method: "run/event", params: started });
            send(value);
            if (frame.method && !beforeInitialized) send({ jsonrpc: "2.0", method: "run/event", params: started });
          };
          respondInitialize(transport, request);
          transport.send = send;
        } else if (request.method === "runtime/snapshot") {
          transport.send({ jsonrpc: "2.0", id: request.id, result: {
            lifecycle: "RUNNING", sessionId: "session-retained", runId, snapshotSequence: 1,
            cursor: 0, events: [started], nextCursor: -1, totalEvents: 1, complete: true,
          } });
        } else throw new Error(`unexpected request ${String(request.method)}`);
      });
      const client = new LongoAppClient(transport, { clientVersion: "recovery-test" });
      const observed: string[] = [];
      client.onEvent((event) => observed.push(event.type));
      const initialized = await client.initialize();
      expect(initialized.snapshots.map((item) => item.runId)).toEqual([runId]);
      expect(observed).toEqual(["initialized", "run/started"]);
      await client.close();
    });
  }

  test("a proven local no-send rejection preserves the active connection", async () => {
    let rejected = false;
    const transport = new MemoryTransport(async (request) => {
      if (request.method === "initialize") respondInitialize(transport, request);
      else if (!rejected) { rejected = true; throw new AppRequestNotSent("local queue capacity"); }
      else transport.send({ jsonrpc: "2.0", id: request.id, result: { accepted: true, reason: "still connected" } });
    });
    const client = new LongoAppClient(transport, { clientVersion: "no-send-test" });
    await client.initialize();
    await expect(client.cancelRun({ runId: "run-test", reason: "test" })).rejects.toBeInstanceOf(AppRequestNotSent);
    expect((await client.cancelRun({ runId: "run-test", reason: "test" })).accepted).toBeTrue();
    await client.close();
  });

  test("malformed remote errors settle the matched request and every other pending request", async () => {
    for (const error of [
      { code: "bad", message: "bad", data: { reasonCode: "protocol.invalid-state" } },
      { code: -32002, message: "bad", data: { reasonCode: "unknown-reason" } },
      { code: -32002, message: "bad", data: { reasonCode: "protocol.invalid-state", extra: true } },
    ]) {
      const requests: Readonly<Record<string, unknown>>[] = [];
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "initialize") respondInitialize(transport, request);
        else requests.push(request);
      });
      const client = new LongoAppClient(transport, { clientVersion: "settlement-test" });
      await client.initialize();
      const first = client.listSessions({ limit: 10, archived: false, cursor: "" }).catch((error: unknown) => error);
      const second = client.listSessions({ limit: 10, archived: false, cursor: "" }).catch((error: unknown) => error);
      while (requests.length < 2) await Promise.resolve();
      transport.send({ jsonrpc: "2.0", id: requests[0]!.id, error });
      const settled = await Promise.race([Promise.all([first, second]), Bun.sleep(500).then(() => "pending")]);
      expect(settled).not.toBe("pending");
      expect((settled as Error[]).every((error) => error instanceof Error)).toBeTrue();
      await client.close();
    }
  });

  test("snapshot pages reject repeated sequences but permit increasing sparse sequences", async () => {
    const firstTransport = new MemoryTransport(async (request) => respondInitialize(firstTransport, request));
    const first = new LongoAppClient(firstTransport, { clientVersion: "snapshot-page-test" });
    const initialized = (await first.initialize()).result;
    await first.close();
    for (const secondSequence of [1, 3]) {
      const runId = `snapshot-pages-${secondSequence}`;
      const snapshotEvents = [
        eventParams("run/started", runId, 1, { state: "RUNNING" }, false),
        { ...eventParams("assistant/delta", runId, secondSequence, { text: "second page" }, false),
          eventId: "distinct-second-page-identity" },
      ];
      const transport = new MemoryTransport(async (request) => {
        if (request.method === "runtime/list") {
          transport.send({ jsonrpc: "2.0", id: request.id, result: {
            runs: [{ runId, sessionId: "session-pages", lifecycle: "RUNNING" }],
          } });
        } else {
          const cursor = (request.params as { cursor: number }).cursor;
          transport.send({ jsonrpc: "2.0", id: request.id, result: {
            lifecycle: "RUNNING", runId, sessionId: "session-pages", snapshotSequence: secondSequence,
            cursor, events: [snapshotEvents[cursor]], nextCursor: cursor === 0 ? 1 : -1,
            totalEvents: 2, complete: true,
          } });
        }
      });
      const client = new LongoAppClient(transport, { clientVersion: "snapshot-page-test" });
      client.resumeInitialization(initialized);
      const observed: AppEvent[] = [];
      client.onEvent((event) => observed.push(event));
      if (secondSequence === 1) {
        await expect(client.reattachRuntime()).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
        expect(observed).toEqual([]);
      } else {
        const snapshots = await client.reattachRuntime();
        expect(snapshots[0]?.events.map((event) => event.sequence)).toEqual([1, 3]);
        expect(observed.map((event) => event.sequence)).toEqual([1, 3]);
      }
      await client.close();
    }
  });

  test("duplicate snapshot event IDs fail before corrupting the replay window", async () => {
    const firstTransport = new MemoryTransport(async (request) => respondInitialize(firstTransport, request));
    const first = new LongoAppClient(firstTransport, { clientVersion: "duplicate-test" });
    const initialized = (await first.initialize()).result;
    await first.close();
    const runId = "duplicate-events";
    const started = eventParams("run/started", runId, 1, { state: "RUNNING" }, false);
    const delta = { ...eventParams("assistant/delta", runId, 2, { text: "hello" }, false), eventId: started.eventId };
    const transport = new MemoryTransport(async (request) => {
      transport.send({ jsonrpc: "2.0", id: request.id, result: request.method === "runtime/list"
        ? { runs: [{ runId, sessionId: "session-duplicate", lifecycle: "RUNNING" }] }
        : { lifecycle: "RUNNING", runId, sessionId: "session-duplicate", snapshotSequence: 2,
          cursor: 0, events: [started, delta], nextCursor: -1, totalEvents: 2, complete: true } });
    });
    const client = new LongoAppClient(transport, { clientVersion: "duplicate-test" });
    client.resumeInitialization(initialized);
    await expect(client.reattachRuntime()).rejects.toMatchObject({ reasonCode: "client.result-invalid" });
    await client.close();
  });
});

function approvalReasonReceipt(reason: string) {
  return {
    sessionId: "session-reason", runId: "run-reason", turnId: "turn-reason", toolCallId: "call-reason",
    approvalId: "approval-reason", toolName: "run_command", argumentsSha256: "e".repeat(64),
    effectKind: "WRITE", policy: "product.exact-effect-approval", requestExpiresAt: "2026-08-16T09:01:00Z",
    outcome: "REJECTED", actor: "local-user", reason, decidedAt: "2026-08-16T09:00:00Z",
    scope: "ONCE", automatic: false, grantScopeId: "", grantKind: "",
  };
}

class MemoryTransport implements AppByteTransport {
  readonly readable: AsyncIterable<Uint8Array>;
  private readonly queue = new AsyncQueue<Uint8Array>();
  private readonly onWrite: (
    request: Readonly<Record<string, unknown>>,
  ) => Promise<void>;
  private closed = false;

  constructor(onWrite: (
    request: Readonly<Record<string, unknown>>,
  ) => Promise<void>) {
    this.onWrite = onWrite;
    this.readable = this.queue.values();
  }

  async write(bytes: Uint8Array): Promise<void> {
    const request = JSON.parse(DECODER.decode(bytes).trim()) as unknown;
    if (typeof request !== "object" || request === null || Array.isArray(request)) {
      throw new Error("Fixture received a non-object request");
    }
    await this.onWrite(request as Readonly<Record<string, unknown>>);
  }

  send(value: unknown, fragmentEveryByte = false): void {
    this.sendRaw(JSON.stringify(value), fragmentEveryByte);
  }

  sendRaw(value: string, fragmentEveryByte = false): void {
    const bytes = ENCODER.encode(`${value}\n`);
    if (fragmentEveryByte) {
      for (let index = 0; index < bytes.length; index++) {
        this.queue.push(bytes.slice(index, index + 1));
      }
    } else {
      this.queue.push(bytes);
    }
  }

  async close(): Promise<TransportExit> {
    if (!this.closed) {
      this.closed = true;
      this.queue.end();
    }
    return { code: 0, signal: null };
  }

  endOutput(): void {
    if (!this.closed) {
      this.closed = true;
      this.queue.end();
    }
  }
}

class AsyncQueue<T> {
  private readonly items: T[] = [];
  private readonly waiters: Array<(value: IteratorResult<T>) => void> = [];
  private ended = false;

  push(value: T): void {
    if (this.ended) {
      throw new Error("Queue is closed");
    }
    const waiter = this.waiters.shift();
    if (waiter === undefined) {
      this.items.push(value);
    } else {
      waiter({ value, done: false });
    }
  }

  end(): void {
    this.ended = true;
    for (const waiter of this.waiters.splice(0)) {
      waiter({ value: undefined, done: true });
    }
  }

  async *values(): AsyncGenerator<T> {
    while (true) {
      const result = await this.next();
      if (result.done) {
        return;
      }
      yield result.value;
    }
  }

  private next(): Promise<IteratorResult<T>> {
    const value = this.items.shift();
    if (value !== undefined) {
      return Promise.resolve({ value, done: false });
    }
    if (this.ended) {
      return Promise.resolve({ value: undefined, done: true });
    }
    return new Promise((resolve) => this.waiters.push(resolve));
  }
}

function event(
  type: string,
  runId: string,
  sequence: number,
  data: Readonly<Record<string, unknown>>,
  authoritative: boolean,
): Readonly<Record<string, unknown>> {
  return {
    jsonrpc: "2.0",
    method: "run/event",
    params: {
      schemaVersion: 1,
      eventId: `event_${runId || "runtime"}_${sequence}`,
      sessionId: "",
      runId,
      turnId: "",
      toolCallId: "",
      sequence,
      occurredAt: "2026-08-09T00:00:00Z",
      type,
      authoritative,
      data,
    },
  };
}

function eventParams(
  type: string,
  runId: string,
  sequence: number,
  data: Readonly<Record<string, unknown>>,
  authoritative: boolean,
): AppEvent {
  return (event(type, runId, sequence, data, authoritative) as {
    readonly params: AppEvent;
  }).params;
}

function submissionText(value: unknown): string {
  if (typeof value !== "object" || value === null
    || !("parts" in value) || !Array.isArray(value.parts)) {
    throw new Error("Fixture received no structured prompt submission");
  }
  return value.parts.map((part) => typeof part === "object" && part !== null
    && "text" in part ? String(part.text) : "").join("");
}

function capabilities(): Readonly<Record<string, boolean>> {
  return {
    assistantDeltas: true,
    approvalRequests: true,
    questionRequests: true,
    artifactRanges: true,
    workspaceDiffPages: true,
  };
}

function productHost() {
  return {
    available: true,
    workspaceName: "longo",
    workspacePath: "/tmp/longo",
    repository: true,
    repositoryRoot: "/tmp/longo",
    branch: "main",
    dirtyKnown: true,
    dirty: false,
    provider: "deepseek",
    model: "deepseek-v4-pro",
    reasoningEffort: "max",
    defaultModelProfileId: "profile-pro",
    modelProfiles: [
      modelProfile("profile-pro", "deepseek-v4-pro", "1.32", "0.044", "3.96"),
      modelProfile("profile-flash", "deepseek-v4-flash", "0.44", "0.014", "1.32"),
    ],
  } as const;
}

function modelProfile(profileId: string, model: string, input: string, cacheRead: string, output: string) {
  return {
    profileId,
    provider: "deepseek",
    model,
    reasoningEffort: "max",
    maxOutputTokens: 131_072,
    capabilities: {
      contextWindowTokens: 1_000_000,
      contextWindowMode: "SHARED",
      promptCacheMode: "AUTOMATIC_PREFIX",
      inputModalities: ["TEXT"],
    },
    pricing: {
      available: true,
      currency: "USD",
      inputPerMillion: input,
      cacheReadPerMillion: cacheRead,
      cacheWritePerMillion: input,
      outputPerMillion: output,
      catalogRevision: "deepseek-official-usd-2026-08-17-peak-offpeak",
      source: "https://api-docs.deepseek.com/quick_start/pricing/",
      rateMode: "SCHEDULED_MAXIMUM",
    },
  };
}

function respondInitialize(
  transport: MemoryTransport,
  request: Readonly<Record<string, unknown>>,
  eventFirst = false,
  sessionModelProfileFork = true,
  sessionHistoricalFork = true,
  deliveryRecovery = true,
  productHostOverride: Readonly<Record<string, unknown>> = productHost(),
  protocolVersion = "2",
): void {
  const response = {
    jsonrpc: "2.0",
    id: request.id,
    result: {
      protocolVersion,
      runtimeVersion: "fixture-runtime",
      lifecycle: "multi-task-process",
      retainedRunIds: [],
      negotiated: capabilities(),
      capabilities: {
        ...capabilities(),
        projectCatalog: true,
        sessionList: true,
        sessionRename: true,
        sessionArchive: true,
        sessionDelete: true,
        sessionLineage: true,
        sessionFork: true,
        sessionModelProfileFork,
        sessionHistoricalFork,
        sessionRecovery: true,
        deliveryRecovery,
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
        planRuns: true,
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
      productHost: productHostOverride,
    },
  };
  const initialized = event("initialized", "", 1, {}, true);
  if (eventFirst) {
    transport.send(initialized);
    transport.send(response);
  } else {
    transport.send(response);
    transport.send(initialized);
  }
}

function sha256(value: string): string {
  return createHash("sha256").update(value, "utf8").digest("hex");
}

async function eventually(predicate: () => boolean): Promise<void> {
  for (let attempt = 0; attempt < 100; attempt++) {
    if (predicate()) {
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 1));
  }
  throw new Error("Condition was not observed");
}

function localDeliveryTarget(deliveryComplete: boolean) {
  return {
    targetHandoff: { kind: "LOCAL", status: "NOT_REQUIRED", targetBranch: "", observedHeadOid: "",
      observedTreeOid: "", reasonCode: "", explanation: "" },
    targetVerification: { status: "NOT_REQUIRED", attemptId: "", verifierSpecRef: "", originalCommandDigest: "",
      targetTreeOid: "", expectedWorkspaceDigest: "", observedWorkspaceDigest: "", evidenceRef: "",
      reasonCode: "", explanation: "" },
    deliveryComplete,
  } as const;
}
