import { describe, expect, test } from "bun:test";
import { PassThrough } from "node:stream";
import type {
  Acknowledgement,
  ApprovalGrantListParams,
  ApprovalGrantListResult,
  ApprovalGrantRevokeParams,
  ApprovalGrantRevokeResult,
  AppEvent,
  ArtifactPageResult,
  ArtifactReadParams,
  InitializeResult,
  ProjectTaskSearchParams,
  ProjectTaskSearchResult,
  RunTextControlParams,
  RunCancelParams,
  RunStartParams,
  RunStartedResult,
  RunInputReceipt,
  SessionLineageParams,
  SessionLineageResult,
  SessionListParams,
  SessionListResult,
  SessionForkParams,
  SessionForkResult,
  SessionRecoverParams,
  SessionAuthorityInfo,
  SessionTranscriptParams,
  SessionTranscriptResult,
  WorkspaceDiffParams,
  WorkspaceDiffResult,
} from "@ohyusu/longo-app-client";
import {
  LongoAppClient,
  type TerminalRunEventProjector,
} from "@ohyusu/longo-app-client";
import { TerminalController } from "../src/controller.js";
import { AppProtocolViolation, AppRemoteError, AppRequestNotSent, AppTransportClosed } from "@ohyusu/longo-app-client";

describe("TerminalController authority admission", () => {
  for (const mode of ["MANAGED", "EPHEMERAL_DEVELOPMENT"] as const) {
    test("rejects " + mode + " before READY or any Run command", async () => {
      const facts = new FakeClient();
      const responses = new PassThrough();
      const methods: string[] = [];
      let replyAuthority!: () => void;
      let observedAuthority!: () => void;
      const authorityRequested = new Promise<void>((resolve) => { observedAuthority = resolve; });
      const send = (frame: unknown): void => {
        responses.write(JSON.stringify(frame) + "\n");
      };
      const client = new LongoAppClient({
        readable: responses,
        async write(bytes) {
          const request = JSON.parse(new TextDecoder().decode(bytes)) as { id: number; method: string };
          methods.push(request.method);
          if (request.method === "initialize") {
            const initialized = await facts.initialize();
            send({ jsonrpc: "2.0", id: request.id, result: { ...initialized.result, lifecycle: "multi-task-process" } });
            send({ jsonrpc: "2.0", method: "run/event", params: initialized.event });
          } else if (request.method === "session/authority") {
            replyAuthority = () => send({ jsonrpc: "2.0", id: request.id, result: {
              available: true, mode, intentVersion: "cfa.command-intent/1", defaultCreateRequest: {},
            } });
            observedAuthority();
          } else {
            throw new Error("Unexpected authority admission request: " + request.method);
          }
        },
        async close() {
          responses.end();
          return { code: 0, signal: null };
        },
      }, { clientVersion: "terminal-authority-admission-test" });
      const controller = new TerminalController(client, { actor: "terminal-test", sessionId: "session_A" });
      try {
        const initializing = controller.initialize().then(
          () => ({ failure: undefined }),
          (failure: unknown) => ({ failure }),
        );
        await authorityRequested;
        expect(controller.getSnapshot().phase).not.toBe("ready");
        expect(await controller.start("Keep this task unsent")).toBeFalse();
        replyAuthority();
        const { failure } = await initializing;
        expect(failure).toBeInstanceOf(Error);
        expect((failure as Error).message).toContain("longo --web");
        expect(controller.getSnapshot().phase).toBe("failed");
        expect(await controller.start("Still do not start a Run")).toBeFalse();
        expect(methods).toEqual(["initialize", "session/authority"]);
      } finally {
        await client.close();
      }
    });
  }

  test("keeps local input closed until its authority observation completes", async () => {
    const client = new FakeClient();
    const observe = client.request.bind(client);
    let release!: () => void;
    let observed!: () => void;
    const entered = new Promise<void>((resolve) => { observed = resolve; });
    const waiting = new Promise<void>((resolve) => { release = resolve; });
    client.request = async (method) => {
      observed();
      await waiting;
      return observe(method);
    };
    const controller = terminalController(client, "session_A");
    const initializing = controller.initialize();
    await entered;
    expect(controller.getSnapshot().phase).not.toBe("ready");
    expect(await controller.start("Keep this task unsent")).toBeFalse();
    expect(client.runStarts).toHaveLength(0);
    release();
    await initializing;
    expect(controller.getSnapshot().phase).toBe("ready");
    expect(await controller.start("Now start the local task")).toBeTrue();
    expect(client.runStarts).toHaveLength(1);
  });

  test("does not infer local execution when authority observation fails", async () => {
    const client = new FakeClient();
    client.request = async () => { throw new Error("authority observation unavailable"); };
    const controller = terminalController(client);
    await expect(controller.initialize()).rejects.toThrow("authority observation unavailable");
    expect(controller.getSnapshot().phase).toBe("failed");
    expect(await controller.start("Keep this task unsent")).toBeFalse();
    expect(client.runStarts).toHaveLength(0);
  });
});

describe("TerminalController empty Session restore", () => {
  const empty: SessionTranscriptResult = {
    sessionId: "session_prepared",
    found: true,
    snapshotVersion: 0,
    beforeSequence: 1,
    items: [],
    hasMore: false,
    nextBeforeSequence: 0,
  };

  function fixture(transcript: SessionTranscriptResult,
    behavior: "normal" | "start-eof" | "partial-start" | "wrong-input" | "silent" | "late" = "normal") {
    const facts = new FakeClient();
    const responses = new PassThrough();
    const calls = { shutdown: 0, close: 0 };
    let acknowledgeShutdown: (() => void) | undefined;
    const transcriptReads: SessionTranscriptParams[] = [];
    const runStarts: RunStartParams[] = [];
    const send = (frame: unknown): void => { responses.write(JSON.stringify(frame) + "\n"); };
    const client = new LongoAppClient({
      readable: responses,
      async write(bytes) {
        const request = JSON.parse(new TextDecoder().decode(bytes)) as {
          id: number; method: string; params: unknown;
        };
        if (request.method === "initialize") {
          const initialized = await facts.initialize();
          send({ jsonrpc: "2.0", id: request.id,
            result: { ...initialized.result, lifecycle: "multi-task-process" } });
          send({ jsonrpc: "2.0", method: "run/event", params: initialized.event });
        } else if (request.method === "session/authority") {
          send({ jsonrpc: "2.0", id: request.id, result: {
            available: false, mode: "UNAVAILABLE", intentVersion: "", defaultCreateRequest: {},
          } });
        } else if (request.method === "session/lineage") {
          send({ jsonrpc: "2.0", id: request.id, result: {
            found: false, selectedSessionId: empty.sessionId, rootSessionId: "", totalSessions: 0, truncated: false, sessions: [],
          } });
        } else if (request.method === "session/transcript") {
          transcriptReads.push(request.params as SessionTranscriptParams);
          send({ jsonrpc: "2.0", id: request.id, result: transcript });
        } else if (request.method === "run/start") {
          const params = request.params as RunStartParams;
          runStarts.push(params);
          if (behavior === "start-eof") { responses.end(); return; }
          if (behavior === "partial-start") { responses.end('{"jsonrpc":"2.0",'); return; }
          send({ jsonrpc: "2.0", id: request.id, result: {
            runId: "run_prepared", inputId: behavior === "wrong-input" ? "different" : params.inputId, outcome: "STARTED",
          } });
        } else if (request.method === "runtime/shutdown") {
          calls.shutdown++;
          acknowledgeShutdown = () => send({ jsonrpc: "2.0", id: request.id, result: { accepted: true } });
          if (behavior === "normal") acknowledgeShutdown();
        } else {
          throw new Error("Unexpected empty Session fixture request: " + request.method);
        }
      },
      async close() {
        calls.close++;
        if (behavior === "late") acknowledgeShutdown?.();
        responses.end();
        return { code: 0, signal: null };
      },
    }, { clientVersion: "terminal-empty-session-test" });
    const controller = new TerminalController(client, {
      actor: "terminal-test", sessionId: empty.sessionId, shutdownTimeoutMilliseconds: 100,
    });
    return { client, controller, transcriptReads, runStarts, calls };
  }

  test("closing after EOF during run/start keeps the original diagnostic", async () => {
    const { controller, calls, runStarts } = fixture(empty, "start-eof");
    await controller.initialize();
    const failure = await controller.start("Private task text").catch((cause: unknown) => cause);
    expect(failure).toBeInstanceOf(AppTransportClosed);
    expect((failure as Error).message).toContain("App-server output closed unexpectedly");
    expect((failure as Error).message).toContain("longo --session-id " + empty.sessionId);
    expect((failure as Error).message).toContain("Input ID: " + runStarts[0]!.inputId);
    expect((failure as Error).message).not.toContain("Private task text");
    await controller.close();
    expect(calls).toEqual({ shutdown: 0, close: 1 });
    expect(controller.getSnapshot().diagnostic).toBe((failure as Error).message);
  });

  test.each([
    ["partial-start", "client.frame-invalid-json"],
    ["wrong-input", "client.result-invalid"],
  ] as const)("keeps the original error and both IDs after a %s receipt", async (behavior, reasonCode) => {
    const { controller, calls, runStarts } = fixture(empty, behavior);
    await controller.initialize();
    const failure = await controller.start("Private task text").catch((cause: unknown) => cause);
    if (!(failure instanceof AppProtocolViolation)) throw new Error("Expected a protocol violation");
    expect(failure.reasonCode).toBe(reasonCode);
    expect(failure.cause).toBeInstanceOf(AppProtocolViolation);
    expect((failure.cause as AppProtocolViolation).reasonCode).toBe(reasonCode);
    expect(failure.message).toContain((failure.cause as Error).message);
    expect(failure.message).toContain("longo --session-id " + empty.sessionId);
    expect(failure.message).toContain("Input ID: " + runStarts[0]!.inputId);
    expect(failure.message).not.toContain("Private task text");
    await controller.close();
    expect(calls).toEqual({ shutdown: 0, close: 1 });
    expect(controller.getSnapshot().diagnostic).toBe(failure.message);
  });

  test.each([
    ["unsent", new AppRequestNotSent("Not written")],
    ["oversized", new AppProtocolViolation("client.request-too-large", "Request too large")],
  ] as const)("a local pre-write rejection does not imply an uncertain start (%s)", async (_, failure) => {
    const { controller, client, runStarts } = fixture(empty);
    await controller.initialize();
    client.startRun = async () => { throw failure; };
    await expect(controller.start("Private task text")).rejects.toBe(failure);
    expect(controller.getSnapshot().diagnostic).toBe(failure.message);
    expect(runStarts).toHaveLength(0);
    await controller.close();
  });

  test("closes the transport after an acknowledged shutdown", async () => {
    const { controller, calls } = fixture(empty);
    await controller.initialize();
    await controller.close();
    expect(controller.getSnapshot().phase).toBe("closed");
    expect(calls).toEqual({ shutdown: 1, close: 1 });
  });

  test.each(["silent", "late"] as const)("closes the transport once after a %s shutdown", async (behavior) => {
    const { controller, client, calls } = fixture(empty, behavior);
    await controller.initialize();
    // Bound this test even if the controller stops enforcing its own deadline.
    const cleanup = setTimeout(() => { void client.close(); }, 2_000);
    try {
      const closing = controller.close();
      expect(controller.close()).toBe(closing);
      await expect(closing).rejects.toThrow("Runtime shutdown timed out");
      expect(controller.getSnapshot().phase).toBe("failed");
      expect(calls).toEqual({ shutdown: 1, close: 1 });
    } finally {
      clearTimeout(cleanup);
      await client.close();
    }
  });

  test("continues a prepared zero-history Session with its exact normal admission", async () => {
    const current = fixture(empty);
    try {
      await current.controller.initialize();
      expect(current.transcriptReads).toEqual([{
        sessionId: empty.sessionId, snapshotVersion: -1, beforeSequence: 0, maxItems: 512,
      }]);
      const restored = current.controller.getSnapshot();
      expect(await current.controller.start("Start the first committed turn")).toBeTrue();
      expect(restored).toMatchObject({
        phase: "ready", sessionId: empty.sessionId, sessionCompletion: "NEW",
        recoveryPrepared: false, conversation: [],
      });
      expect(restored.diagnostic).not.toContain("recovery is required");
      expect(current.runStarts).toHaveLength(1);
      expect(current.runStarts[0]).toMatchObject({
        sessionId: empty.sessionId, intent: "NORMAL",
      });
    } finally {
      await current.client.close();
    }
  });

  test("does not treat an empty visible page with committed history as new", async () => {
    const current = fixture({ ...empty, snapshotVersion: 3, beforeSequence: 4 });
    try {
      await current.controller.initialize();
      expect(current.controller.getSnapshot().sessionCompletion).toBe("INCOMPLETE");
      expect(await current.controller.start("Do not bypass recovery")).toBeFalse();
      expect(current.runStarts).toEqual([]);
    } finally {
      await current.client.close();
    }
  });

  for (const [label, changes] of [
    ["foreign Session", { sessionId: "session_other" }],
    ["missing-result cursor", { beforeSequence: 0 }],
    ["continued empty page", { hasMore: true, nextBeforeSequence: 1 }],
  ] as const) {
    test("rejects " + label + " through the original SDK boundary", async () => {
      const current = fixture({ ...empty, ...changes });
      try {
        await expect(current.controller.initialize()).rejects.toThrow("session/transcript");
        expect(current.controller.getSnapshot().phase).toBe("failed");
        expect(await current.controller.start("Do not admit malformed history")).toBeFalse();
        expect(current.runStarts).toEqual([]);
      } finally {
        await current.client.close();
      }
    });
  }
});

describe("TerminalController text controls", () => {
  test("explains a native Windows sandbox refusal and keeps the task ready to retry", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_A");
    await controller.initialize();
    const original = client.startRun.bind(client);
    const attempts: RunStartParams[] = [];
    client.startRun = async (params) => {
      attempts.push(params);
      if (attempts.length === 1) {
        throw new AppRemoteError(params.inputId, -32005, "protocol.invalid-state", "private server diagnostic");
      }
      return original(params);
    };
    expect(await controller.start("Review this file")).toBeFalse();
    const rejected = controller.getSnapshot();
    expect(rejected.phase).toBe("ready");
    expect(rejected.diagnostic).toBe(
      "Task not started. Native Windows has no command sandbox. Use Plan mode to read the project, or run coding tasks on macOS or Linux with a supported sandbox.",
    );
    expect(rejected.diagnostic).not.toContain("private server diagnostic");
    expect(await controller.start("Review this file")).toBeTrue();
    expect(attempts[1]).toEqual(attempts[0]);
  });

  test("keeps start admission visible and the original Session fixed until accepted", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_A");
    await controller.initialize();
    const originalStart = client.startRun.bind(client);
    let release!: () => void;
    client.startRun = async (params) => {
      await new Promise<void>((resolve) => { release = resolve; });
      return originalStart(params);
    };
    const started = controller.start("First prompt");
    expect(controller.getSnapshot().phase).toBe("starting");
    expect(await controller.start("Keep second draft")).toBeFalse();
    expect(controller.newSession()).toBeFalse();
    await controller.openSessionPicker();
    expect(controller.getSnapshot().sessionPicker).toBeUndefined();
    expect(await controller.forkSession()).toBeFalse();
    release();
    expect(await started).toBeTrue();
    expect(controller.getSnapshot().sessionId).toBe("session_A");
    expect(client.runStarts).toHaveLength(1);
    expect(client.runStarts[0]?.sessionId).toBe("session_A");
  });

  test("continues the newest project session before starting", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_new");
    await controller.initialize();

    expect(await controller.continueMostRecent()).toBeTrue();
    expect(controller.getSnapshot().conversation.map((item) => [
      item.role,
      item.content,
      item.restored,
    ])).toEqual([
      ["user", "Original committed prompt", true],
      ["assistant", "Original committed answer", true],
    ]);
    await controller.start("Continue the fix");

    expect(client.runStarts[0]?.sessionId).toBe("session_recent");
    expect(controller.getSnapshot().sessionId).toBe("session_recent");
  });

  test("searches and selects a session without creating terminal-owned state", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_new");
    await controller.initialize();
    await controller.openSessionPicker();

    controller.searchSessions("workspace HIGH completed");
    expect(controller.getSnapshot().sessionPicker?.filtered)
      .toHaveLength(1);
    expect(await controller.chooseSession()).toBeTrue();
    await controller.start("Resume selected work");

    expect(client.runStarts[0]?.sessionId).toBe("session_older");
    expect(controller.getSnapshot().sessionPicker).toBeUndefined();
  });

  test("resumes an older project Session using Host cursors and the current search", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_new");
    await controller.initialize();
    const fixture = await client.listSessions({ limit: 2, archived: false, cursor: "" });
    const calls: string[] = [];
    let release!: () => void;
    const gate = new Promise<void>((resolve) => { release = resolve; });
    client.listSessions = async ({ cursor, archived }) => {
      expect(archived).toBeFalse();
      calls.push(cursor);
      if (cursor === "") return { sessions: fixture.sessions.slice(0, 1), nextCursor: "host_2", totalSessions: 2 };
      expect(cursor).toBe("host_2");
      await gate;
      return { sessions: fixture.sessions.slice(1), nextCursor: "", totalSessions: 2 };
    };
    await controller.openSessionPicker("protocol");
    const older = controller.moveSessionPage(1);
    expect(controller.getSnapshot().sessionPicker?.page?.loading).toBeTrue();
    await controller.moveSessionPage(1);
    controller.searchSessions("workspace HIGH");
    release();
    await older;
    expect(controller.getSnapshot().sessionPicker).toMatchObject({
      query: "workspace HIGH", totalSessions: 2, page: { nextCursor: "", loading: false },
    });
    expect(controller.getSnapshot().sessionPicker?.filtered.map((s) => s.sessionId)).toEqual(["session_older"]);
    await controller.moveSessionPage(1);
    await controller.moveSessionPage(-1);
    expect(controller.getSnapshot().sessionPicker?.filtered).toEqual([]);
    await controller.moveSessionPage(-1);
    await controller.moveSessionPage(1);
    expect(calls).toEqual(["", "host_2", "", "host_2"]);
    expect(await controller.chooseSession()).toBeTrue();
    expect(await controller.start("Continue the earlier investigation")).toBeTrue();
    expect(client.runStarts[0]?.sessionId).toBe("session_older");
  });

  test.each([false, true])("a late page cannot replace a reopened picker (failed=%p)", async (failed) => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_new");
    await controller.initialize();
    const fixture = await client.listSessions({ limit: 2, archived: false, cursor: "" });
    let release!: () => void;
    const gate = new Promise<void>((resolve) => { release = resolve; });
    client.listSessions = async ({ cursor }) => {
      if (!cursor) return { sessions: fixture.sessions.slice(0, 1), nextCursor: "host_2", totalSessions: 2 };
      await gate;
      if (failed) throw new Error("Session directory cursor no longer identifies this collection");
      return { sessions: fixture.sessions.slice(1), nextCursor: "", totalSessions: 2 };
    };
    await controller.openSessionPicker();
    const pending = controller.moveSessionPage(1);
    controller.closeSessionPicker();
    await controller.openSessionPicker("protocol");
    const reopened = controller.getSnapshot();
    release();
    await pending;
    expect(controller.getSnapshot()).toBe(reopened);
  });

  test("falls back once on a legacy Host and keeps only exact current-workspace matches", async () => {
    const client = new FakeClient();
    client.catalogWorkspace = "/projects/shop";
    const controller = terminalController(client, "session_new");
    const fixture = await client.listSessions({ limit: 2, archived: false, cursor: "" });
    client.listSessions = async ({cursor}) => ({
      sessions: cursor ? fixture.sessions.slice(1) : fixture.sessions.slice(0, 1),
      nextCursor: cursor ? "" : "older", totalSessions: 2,
    });
    const searches: ProjectTaskSearchParams[] = [];
    client.searchProjectTasks = async (params) => {
      searches.push(params);
      if (params.workspacePath) throw new AppRemoteError("scope", -32602, "protocol.invalid-params", "Unknown params field: workspacePath");
      return { totalMatches: 4, truncated: true, matches: [
        { workspacePath: "/projects/shop-copy", projectName: "shop", session: { ...fixture.sessions[0]!, sessionId: "foreign" } },
        ...fixture.sessions.map(session => ({ workspacePath: "/projects/shop", projectName: "shop", session })),
      ] };
    };
    await controller.initialize();
    await controller.openSessionPicker("deepseek");
    expect(controller.getSnapshot().sessionPicker?.filtered.map(s => s.sessionId)).toEqual(["session_recent", "session_older"]);
    expect(controller.getSnapshot().sessionPicker?.catalogSearch).toMatchObject({ state: "complete", scope: "catalog", total: 4, returned: 3, truncated: true });
    await controller.moveSessionPage(1);
    await controller.searchSessionCatalog();
    const global = { query: "deepseek", limit: 100, archived: false };
    expect(searches).toEqual([{ ...global, workspacePath: "/projects/shop" }, global]);
    expect(await controller.chooseSession()).toBeTrue();
    expect(controller.getSnapshot().sessionId).toBe("session_older");
  });

  test.each(["edit", "close"] as const)("discards a directory search after %s without loading again", async (action) => {
    const client = new FakeClient();
    client.catalogWorkspace = "/projects/shop";
    const page = await client.listSessions({ limit: 1, archived: false, cursor: "" });
    client.listSessions = async () => ({ ...page, totalSessions: 2, nextCursor: "next" });
    const controller = terminalController(client, "session_new");
    await controller.initialize();
    await controller.openSessionPicker();
    let release!: () => void;
    let requests = 0;
    client.searchProjectTasks = async () => {
      requests++;
      await new Promise<void>(resolve => { release = resolve; });
      throw new AppRemoteError("scope", -32602, "protocol.invalid-params", "Unknown params field: workspacePath");
    };
    controller.searchSessions("Fix");
    const loading = controller.searchSessionCatalog();
    await controller.searchSessionCatalog();
    if (action === "edit") controller.searchSessions("other phrase");
    else controller.closeSessionPicker();
    const current = controller.getSnapshot();
    release();
    await loading;
    expect(controller.getSnapshot()).toBe(current);
    expect(requests).toBe(1);
  });

  test("only opens the latest picker when an older directory read returns late", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_new");
    await controller.initialize();
    const page = await client.listSessions({ limit: 2, archived: false, cursor: "" });
    let release!: () => void;
    let reads = 0;
    client.listSessions = async () => {
      if (++reads === 1) await new Promise<void>(resolve => { release = resolve; });
      return page;
    };
    const old = controller.openSessionPicker("old query");
    await controller.openSessionPicker("latest query");
    const current = controller.getSnapshot();
    release();
    await old;
    expect(controller.getSnapshot()).toBe(current);
    expect(current.sessionPicker?.query).toBe("latest query");
  });

  test.each(["stale cursor", "closed transport"])("handles a page failure caused by a %s", async (failure) => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_new");
    await controller.initialize();
    const fixture = await client.listSessions({ limit: 1, archived: false, cursor: "" });
    client.listSessions = async ({ cursor }) => {
      if (cursor) {
        if (failure === "closed transport") throw new AppTransportClosed("App-server output closed unexpectedly");
        throw new Error("Session directory cursor no longer identifies this collection");
      }
      return { ...fixture, nextCursor: "host_2", totalSessions: 2 };
    };
    await controller.openSessionPicker();
    await controller.moveSessionPage(1);
    if (failure === "closed transport") {
      expect(controller.getSnapshot().phase).toBe("failed");
      expect(controller.getSnapshot().sessionPicker).toBeUndefined();
      expect(controller.getSnapshot().diagnostic).toContain("closed unexpectedly");
      return;
    }
    expect(controller.getSnapshot().sessionPicker?.page?.loading).toBeFalse();
    expect(controller.getSnapshot().diagnostic).toContain("reopen /resume");
    expect(await controller.chooseSession()).toBeTrue();
    expect(controller.getSnapshot().sessionId).toBe("session_recent");
  });

  test("navigates a parent-closed branch family and retains search ancestry", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();

    await controller.openSessionLineage("protocol");

    const picker = controller.getSnapshot().sessionPicker;
    expect(picker?.mode).toBe("lineage");
    expect(picker?.filtered.map((session) => session.sessionId)).toEqual([
      "session_older",
      "session_recent",
    ]);
    expect(picker?.selectedIndex).toBe(1);
    expect(picker?.depthBySessionId).toEqual({
      session_older: 0,
      session_recent: 1,
    });

    controller.moveSessionSelection(-1);
    expect(await controller.chooseSession()).toBeTrue();
    expect(controller.getSnapshot().sessionId).toBe("session_older");
    expect(controller.getSnapshot().sessionPicker).toBeUndefined();
  });

  test("submits capability-gated steering and follow-up without claiming consumption", async () => {
    const client = new FakeClient();
    const controller = terminalController(client);
    await controller.initialize();
    await controller.start("Fix the bug");

    expect(await controller.steer("Do not change the public API")).toBeTrue();
    expect(await controller.followUp("Run integration tests")).toBeTrue();
    expect(client.steering[0]?.prompt.parts[0]?.text)
      .toBe("Do not change the public API");
    expect(client.followUps[0]?.prompt.parts[0]?.text)
      .toBe("Run integration tests");
    expect(controller.getSnapshot().activities.at(-2)?.authoritative).toBeFalse();
    expect(controller.getSnapshot().activities.at(-1)?.title).toBe("FOLLOW-UP QUEUED");
  });

  test("preserves multiline whitespace through the controller protocol boundary", async () => {
    const client = new FakeClient();
    const controller = terminalController(client);
    await controller.initialize();

    await controller.start("  inspect this\r\n    exactly  ");
    expect(client.runStarts[0]?.prompt.parts[0]?.text)
      .toBe("  inspect this\n    exactly  ");
    expect(await controller.steer("  keep\r\n    indentation  ")).toBeTrue();
    expect(await controller.followUp("\tthen verify\n  all  ")).toBeTrue();
    expect(client.steering[0]?.prompt.parts[0]?.text)
      .toBe("  keep\n    indentation  ");
    expect(client.followUps[0]?.prompt.parts[0]?.text)
      .toBe("\tthen verify\n  all  ");
  });

  test("reuses the same input identity after a transport-uncertain control attempt", async () => {
    const client = new FakeClient();
    client.steerFailuresRemaining = 1;
    const controller = terminalController(client);
    await controller.initialize();
    await controller.start("Fix the bug");

    expect(await controller.steer("Keep the public API stable")).toBeFalse();
    expect(await controller.steer("Keep the public API stable")).toBeTrue();
    expect(client.steering).toHaveLength(2);
    expect(client.steering[0]?.inputId).toBe(client.steering[1]?.inputId);
    expect(client.steering[0]?.inputId).toStartWith("msg_");
  });

  test("shows the retained placement when retrying a promoted follow-up", async () => {
    const client = new FakeClient();
    client.followUp = async params => {
      client.followUps.push(params);
      if (client.followUps.length === 1) throw new Error("transport response was lost");
      return {
        accepted: true,
        inputId: params.inputId,
        placement: "STEERING",
        reason: "Input was already accepted",
      };
    };
    const controller = terminalController(client);
    await controller.initialize();
    await controller.start("Fix the bug");

    expect(await controller.followUp("Verify both clients")).toBeFalse();
    expect(await controller.followUp("Verify both clients")).toBeTrue();
    expect(client.followUps[1]?.inputId).toBe(client.followUps[0]?.inputId);
    expect(controller.getSnapshot().activities.at(-1)).toMatchObject({
      title: "STEERING ACCEPTED",
      type: "ui/steer",
    });
  });

  test("keeps a normal Runtime rejection diagnostic instead of failing the terminal", async () => {
    const client = new FakeClient();
    client.steerAcknowledgement = {
      accepted: false,
      reason: "safe boundary already passed",
      inputId: "msg_rejected_steer",
      placement: "STEERING",
    };
    const controller = terminalController(client);
    await controller.initialize();
    await controller.start("Fix the bug");

    expect(await controller.steer("Stop editing tests")).toBeFalse();
    expect(controller.getSnapshot().phase).toBe("running");
    expect(controller.getSnapshot().diagnostic).toContain("safe boundary already passed");
  });

  test("does not send a control the Runtime did not advertise", async () => {
    const client = new FakeClient({ steer: false, followUp: false });
    const controller = terminalController(client);
    await controller.initialize();
    await controller.start("Fix the bug");

    expect(await controller.steer("Try another file")).toBeFalse();
    expect(client.steering).toHaveLength(0);
    expect(controller.getSnapshot().diagnostic).toContain("does not advertise steer");
  });

  test("binds a workspace-change request to a single run and its input identity", async () => {
    const client = new FakeClient({ steer: true, followUp: true }, true);
    const controller = terminalController(client, "session-intent");
    await controller.initialize();
    const start = client.startRun.bind(client);
    let rejected = false;
    const received: RunStartParams[] = [];
    client.startRun = async params => {
      received.push(params);
      if (rejected) throw new AppRemoteError(params.inputId, -32002, "protocol.invalid-state", "Not ready");
      return start(params);
    };
    const task = "Review the existing implementation";
    expect(await controller.start(task, "workspace-change")).toBeTrue();
    await controller.waitForTerminal();
    expect(await controller.start(task)).toBeTrue();
    await controller.waitForTerminal();
    rejected = true;
    expect(await controller.start(task, "workspace-change")).toBeFalse();
    expect(await controller.start(task, "workspace-change")).toBeFalse();
    expect(await controller.start(task)).toBeFalse();
    expect(received.map(params => params.metadata["code.delivery"])).toEqual([
      "workspace-change", undefined, "workspace-change", "workspace-change", undefined,
    ]);
    expect(received[2]!.inputId).toBe(received[3]!.inputId);
    expect(received[4]!.inputId).not.toBe(received[3]!.inputId);
    expect(received[0]!.prompt.metadata).not.toHaveProperty("code.delivery");
  });

  for (const next of ["ready", "next-run"] as const) {
    for (const response of ["acknowledgement", "rejection"] as const) {
      test(`a late cancellation ${response} preserves the ${next} view`, async () => {
        const client = new FakeClient({ steer: true, followUp: true }, true);
        const terminal = client.waitForTerminal.bind(client);
        let finish!: () => void;
        const finishing = new Promise<void>(resolve => { finish = resolve; });
        client.waitForTerminal = async runId => {
          if (runId !== "run-1") return new Promise(() => undefined);
          await finishing;
          return terminal(runId);
        };
        let acknowledge!: (result: Acknowledgement) => void;
        let reject!: (cause: unknown) => void;
        const receipt = new Promise<Acknowledgement>((resolve, fail) => { acknowledge = resolve; reject = fail; });
        client.cancelRun = params => {
          expect(params.runId).toBe("run-1");
          return receipt;
        };
        const controller = terminalController(client, "session-cancel-owner");
        await controller.initialize();
        expect(await controller.start("First task")).toBeTrue();
        const cancelling = controller.cancel();
        finish();
        await controller.waitForTerminal();
        if (next === "next-run") expect(await controller.start("Second task")).toBeTrue();
        const snapshot = controller.getSnapshot();

        if (response === "acknowledgement") acknowledge({ accepted: false, reason: "Old Run already completed" });
        else reject(new AppRemoteError("old-cancel", -32002, "protocol.invalid-state", "Old Run is already terminal"));
        await cancelling;

        expect(controller.getSnapshot()).toBe(snapshot);
        expect(snapshot.phase).toBe(next === "next-run" ? "running" : "ready");
      });
    }
  }

  for (const response of ["acknowledgement", "rejection"] as const) {
    test(`a current cancellation ${response} remains visible`, async () => {
      const client = new FakeClient();
      client.cancelRun = async () => {
        if (response === "rejection") {
          throw new AppRemoteError("current-cancel", -32002, "protocol.invalid-state", "Current cancellation rejected");
        }
        return { accepted: true, reason: "Current cancellation requested" };
      };
      const controller = terminalController(client);
      await controller.initialize();
      await controller.start("Current task");
      await controller.cancel();
      expect(controller.getSnapshot().diagnostic).toContain("Current cancellation");
      expect(controller.getSnapshot().phase).toBe(response === "rejection" ? "failed" : "running");
    });
  }

  test("returns to ready and preserves verified conversation across repeated tasks", async () => {
    const client = new FakeClient({ steer: true, followUp: true }, true);
    const controller = terminalController(client, "session-sequential");
    await controller.initialize();

    await controller.start("First task");
    expect((await controller.waitForTerminal()).phase).toBe("ready");
    await controller.start("Second task");
    const snapshot = await controller.waitForTerminal();

    expect(client.runStarts).toHaveLength(2);
    expect(snapshot.phase).toBe("ready");
    expect(snapshot.authoritativeFinal).toBe("verified answer 2");
    expect(snapshot.deliveryEvidence).toMatchObject({
      status: "COMPLETED",
      changeCount: 1,
      diffState: "COMPLETE",
      verification: { admitted: true, relation: "CURRENT" },
    });
    expect(snapshot.deliveryEvidence?.changeEntries[0]?.path).toBe("src/Main.java");
    expect(client.diffReads).toHaveLength(2);
    expect(snapshot.conversation.map((item) => [item.role, item.content])).toEqual([
      ["user", "First task"],
      ["assistant", "verified answer 1"],
      ["user", "Second task"],
    ]);

    const sourceSession = snapshot.sessionId;
    expect(await controller.forkSession()).toBeTrue();
    const branch = controller.getSnapshot();
    expect(branch.sessionId).not.toBe(sourceSession);
    expect(branch.authoritativeFinal).toBe("");
    expect(branch.runId).toBe("");
    expect(branch.terminalReason).toBe("");
    expect(branch.deliveryEvidence).toBeUndefined();
    expect(branch.usage).toBeUndefined();
    expect(await controller.openArtifact(1)).toBeFalse();
    expect(client.artifactReads).toHaveLength(0);
    expect(client.forks[0]).toEqual({
      sourceSessionId: sourceSession,
      targetSessionId: branch.sessionId,
      sourceVersion: -1,
      modelProfile: "INHERIT",
    });
    await controller.start("Continue on the branch only");
    await controller.waitForTerminal();
    expect(client.runStarts[2]?.sessionId).toBe(branch.sessionId);

    expect(controller.newSession()).toBeTrue();
    const fresh = controller.getSnapshot();
    expect(fresh.sessionId).toStartWith("session_");
    expect(fresh.sessionId).not.toBe("session-sequential");
    expect(fresh.conversation).toHaveLength(0);
    expect(fresh.authoritativeFinal).toBe("");
    await controller.start("First task in the new session");
    expect(client.runStarts[3]?.sessionId).toBe(fresh.sessionId);
  });

  test("opens only advertised artifacts and pages split UTF-8 without control loss", async () => {
    const client = new FakeClient({ steer: true, followUp: true }, true);
    const controller = terminalController(client, "session-artifact");
    await controller.initialize();
    await controller.start("Run verification and retain its output");
    await controller.waitForTerminal();

    expect(await controller.openArtifact(2)).toBeFalse();
    expect(controller.getSnapshot().diagnostic).toContain("was not advertised");
    expect(await controller.openArtifact(1)).toBeTrue();
    let viewer = controller.getSnapshot().artifactViewer;
    expect(viewer?.artifactIndex).toBe(1);
    expect(viewer?.pages[0]).toMatchObject({
      format: "UTF8",
      content: "start ",
      pendingUtf8Bytes: 1,
      endOfArtifact: false,
    });

    expect(await controller.nextArtifactPage()).toBeTrue();
    viewer = controller.getSnapshot().artifactViewer;
    expect(viewer?.pages[1]).toMatchObject({
      format: "UTF8",
      content: "€ end\n",
      pendingUtf8Bytes: 0,
      endOfArtifact: true,
    });
    expect(client.artifactReads.map((read) => read.offset)).toEqual([0, 7]);
    expect(controller.previousArtifactPage()).toBeTrue();
    expect(controller.getSnapshot().artifactViewer?.selectedPage).toBe(0);
    controller.closeArtifact();
    expect(controller.getSnapshot().artifactViewer).toBeUndefined();
  });

  test("branches onto the current profile without mutating the source view", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session-profile-source");
    await controller.initialize();

    expect(await controller.forkSession("CURRENT")).toBeTrue();

    expect(client.forks[0]).toMatchObject({
      sourceSessionId: "session-profile-source",
      modelProfile: "CURRENT",
    });
    expect(controller.getSnapshot().diagnostic)
      .toContain("current profile deepseek/deepseek-v4-flash:high");
    expect(controller.getSnapshot().diagnostic)
      .toContain("source remains unchanged");
  });

  test("loads the actual fork when the source advanced in another terminal", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    expect(controller.getSnapshot().conversation.at(-1)?.content).toBe("Original committed answer");

    const fork = client.forkSession.bind(client);
    client.forkSession = async params => ({ ...await fork(params), sourceVersion: 6 });
    const read = client.readSessionTranscript.bind(client);
    client.readSessionTranscript = async params => {
      const page = await read(params);
      const answer = page.items.at(-1)!;
      return {
        ...page, snapshotVersion: 6, beforeSequence: 7,
        items: [...page.items, { ...answer, sequence: 6, messageId: "new-answer", content: "New committed tip" }],
      };
    };

    expect(await controller.forkSession()).toBeTrue();
    expect(controller.getSnapshot().sessionId).toBe(client.forks[0]!.targetSessionId);
    expect(controller.getSnapshot().conversation.at(-1)?.content).toBe("New committed tip");
  });

  test.each(["lineage", "recent"] as const)("can still start after the %s picker read is refused", async picker => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    const unavailable = async () => {
      throw new AppRemoteError("read", -32603, "protocol.internal-error", "Session directory exceeds its read budget");
    };
    client.sessionLineage = unavailable;
    client.listSessions = unavailable;
    if (picker === "lineage") await controller.openSessionLineage();
    else await controller.openSessionPicker();

    expect(controller.getSnapshot().phase).toBe("ready");
    expect(controller.getSnapshot().diagnostic).toContain("Session directory exceeds its read budget");
    expect(await controller.start("Continue on the selected session")).toBeTrue();
    expect(client.runStarts[0]?.sessionId).toBe("session_recent");
  });

  test("retries the branch history without creating a second branch after a refused read", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    const read = client.readSessionTranscript.bind(client);
    client.readSessionTranscript = async () => {
      throw new AppRemoteError("history", -32603, "protocol.internal-error", "Session history unavailable");
    };

    expect(await controller.forkSession("INHERIT", 4)).toBeTrue();
    expect(controller.getSnapshot().sessionId).toBe(client.forks[0]!.targetSessionId);
    expect(controller.getSnapshot().diagnostic).toContain("Retry /history");
    client.readSessionTranscript = read;
    expect(await controller.refreshSessionTranscript()).toBeTrue();
    expect(client.forks).toHaveLength(1);
    expect(controller.getSnapshot().conversation.at(-1)?.content).toBe("Original committed answer");
  });

  test("branches from an explicit completed historical version and refreshes it", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();

    expect(await controller.forkSession("INHERIT", 4)).toBeTrue();
    expect(client.forks[0]).toMatchObject({
      sourceSessionId: "session_recent",
      sourceVersion: 4,
      modelProfile: "INHERIT",
    });
    expect(controller.getSnapshot().diagnostic)
      .toContain("historical committed version 4");
    expect(await controller.refreshSessionTranscript()).toBeTrue();
  });

  test("blocks blind continuation and prepares an explicit recovery branch", async () => {
    const client = new FakeClient();
    client.incomplete = true;
    const controller = terminalController(client, "session_recent");
    await controller.initialize();

    expect(controller.getSnapshot().sessionCompletion).toBe("INCOMPLETE");
    await controller.start("Blindly continue");
    expect(client.runStarts).toHaveLength(0);
    expect(controller.getSnapshot().diagnostic).toContain("use /recover");

    const draft = await controller.recoverSession();

    expect(draft).toBe(
      "Continue this interrupted coding task safely from the verified recovery point. "
      + "Keep confirmed file changes and successful checks; do not repeat them or add substitute checks. "
      + "Reconcile only uncertain external effects before deciding whether to repeat them. "
      + "Keep every user-visible progress update and the final response in English.",
    );
    expect(client.recoveries[0]).toMatchObject({
      sourceSessionId: "session_recent",
      modelProfile: "INHERIT",
    });
    expect(controller.getSnapshot().sessionId).not.toBe("session_recent");
    expect(controller.getSnapshot().recoveryPrepared).toBeTrue();

    await controller.start(draft ?? "");
    expect(client.runStarts).toHaveLength(1);
    expect(client.runStarts[0]?.sessionId)
      .toBe(controller.getSnapshot().sessionId);
    expect(client.runStarts[0]?.intent).toBe("RECOVERY");
  });

  test("prepares explicit partial-delivery recovery without inventing a new change", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    const draft = controller.prepareDeliveryRecovery();

    expect(draft).toContain("exact partial delivery");
    expect(draft).toContain("Do not make an unrelated edit");
    expect(controller.getSnapshot().deliveryRecoveryPrepared).toBeTrue();

    await controller.start(draft ?? "");
    expect(client.runStarts).toHaveLength(1);
    expect(client.runStarts[0]).toMatchObject({
      sessionId: "session_recent",
      intent: "DELIVERY_RECOVERY",
    });
  });

  test.each(["initialize", "resume", "history"] as const)(
    "restores the host-issued recovery intent on %s", async (entry) => {
      const client = new FakeClient();
      client.incomplete = true;
      const directory = await client.listSessions({ limit: 2, archived: false, cursor: "" });
      const recovery = { ...directory.sessions[0]!, messageCount: 5, continuation: "RECOVERY" as const };
      const family = await client.sessionLineage({ sessionId: recovery.sessionId, limit: 512 });
      client.sessionLineage = async () => ({ ...family, sessions: [family.sessions[0]!, recovery] });
      client.listSessions = async () => ({ ...directory, sessions: [recovery] });
      const controller = terminalController(client, entry === "resume" ? "session_new" : recovery.sessionId);
      await controller.initialize();
      if (entry === "resume") {
        await controller.openSessionPicker();
        expect(await controller.chooseSession()).toBeTrue();
      }
      if (entry === "history") expect(await controller.refreshSessionTranscript()).toBeTrue();
      const draft = await controller.recoverSession();
      expect(draft).toBeString();
      expect(await controller.recoverSession()).toBe(draft);
      expect(controller.getSnapshot().sessionId).toBe(recovery.sessionId);
      expect(await controller.start(draft!)).toBeTrue();
      expect(client.runStarts[0]).toMatchObject({ sessionId: recovery.sessionId, intent: "RECOVERY" });
      expect(client.recoveries).toHaveLength(0);
    },
  );

  test("honors a required recovery even when the transcript ends in assistant text", async () => {
    const client = new FakeClient();
    const family = await client.sessionLineage({ sessionId: "session_recent", limit: 512 });
    client.sessionLineage = async () => ({ ...family, sessions: [family.sessions[0]!, {
      ...family.sessions[1]!, completion: "INCOMPLETE", continuation: "RECOVERY_REQUIRED",
    }] });
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    expect(await controller.start("Continue interrupted work")).toBeFalse();
    expect(client.runStarts).toHaveLength(0);
    expect(controller.getSnapshot().sessionCompletion).toBe("INCOMPLETE");
  });

  test("keeps the verification draft bound to the same committed snapshot across history reads", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    const draft = controller.prepareDeliveryRecovery();
    expect(await controller.refreshSessionTranscript()).toBeTrue();
    expect(await controller.start(draft ?? "")).toBeTrue();
    expect(client.runStarts[0]?.intent).toBe("DELIVERY_RECOVERY");
  });

  test("a delayed history response cannot restore an older completed snapshot", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    const read = client.readSessionTranscript.bind(client);
    const older = await read({ sessionId: "session_recent", snapshotVersion: -1, beforeSequence: 0, maxItems: 16 });
    let release!: (page: SessionTranscriptResult) => void;
    client.readSessionTranscript = () => new Promise(resolve => { release = resolve; });
    const pending = controller.refreshSessionTranscript();
    client.readSessionTranscript = read;
    client.incomplete = true;
    expect(await controller.refreshSessionTranscript()).toBeTrue();
    release(older);
    expect(await pending).toBeFalse();
    const state = controller.getSnapshot();
    expect(state.conversation.at(-1)?.content).toBe("Interrupted task prompt");
    expect(state.sessionCompletion).toBe("INCOMPLETE");
    expect(await controller.start("Continue")).toBeFalse();
    expect(client.runStarts).toHaveLength(0);
  });

  test("history keeps the same-version directory requirement without lineage support", async () => {
    const client = new FakeClient({ steer: true, followUp: true, sessionLineage: false });
    const directory = await client.listSessions({ limit: 1, archived: false, cursor: "" });
    const required = { ...directory.sessions[0]!, completion: "INCOMPLETE" as const, continuation: "RECOVERY_REQUIRED" as const };
    client.listSessions = async () => ({ ...directory, sessions: [required] });
    client.sessionLineage = async () => { throw new Error("Unexpected lineage request"); };
    const controller = terminalController(client, "session_new");
    await controller.initialize();
    expect(await controller.continueMostRecent()).toBeTrue();
    expect(await controller.refreshSessionTranscript()).toBeTrue();
    expect(controller.getSnapshot().conversation.at(-1)?.role).toBe("assistant");
    expect(controller.getSnapshot().sessionCompletion).toBe("INCOMPLETE");
    expect(await controller.start("Continue")).toBeFalse();
    expect(client.runStarts).toHaveLength(0);
  });

  test("a newer completed version clears the prior verification draft", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    expect(controller.prepareDeliveryRecovery()).toBeString();
    const prior = await client.readSessionTranscript({ sessionId: "session_recent", snapshotVersion: -1, beforeSequence: 0, maxItems: 16 });
    const answer = { ...prior.items.at(-1)!, sequence: 5, messageId: "new-answer", content: "New committed answer" };
    client.readSessionTranscript = async () => ({ ...prior, snapshotVersion: 5, beforeSequence: 6, items: [...prior.items, answer] });
    expect(await controller.refreshSessionTranscript()).toBeTrue();
    expect(controller.getSnapshot().sessionCompletion).toBe("COMPLETED");
    expect(controller.getSnapshot().deliveryRecoveryPrepared).toBeFalse();
    expect(await controller.start("Another task")).toBeTrue();
    expect(client.runStarts[0]?.intent).toBe("NORMAL");
  });

  test.each(["unchanged", "unavailable", "read-failed"] as const)(
    "duplicate start acknowledgement consumes verification intent when history is %s", async mode => {
      const client = new FakeClient({ steer: true, followUp: true, sessionTranscript: mode !== "unavailable" });
      const controller = terminalController(client, "session_new");
      await controller.initialize();
      expect(await controller.continueMostRecent()).toBeTrue();
      const draft = controller.prepareDeliveryRecovery();
      expect(draft).toBeString();
      if (mode === "read-failed") client.readSessionTranscript = async () => { throw new Error("History unavailable"); };
      client.startRun = async params => {
        client.runStarts.push(params);
        return { runId: "original-run", inputId: params.inputId, outcome: "ALREADY_COMMITTED" };
      };
      expect(await controller.start(draft!)).toBeTrue();
      expect(controller.getSnapshot().phase).toBe("ready");
      expect(controller.getSnapshot().deliveryRecoveryPrepared).toBeFalse();
      expect(client.runStarts.map(start => start.intent)).toEqual(["DELIVERY_RECOVERY"]);
    });

  test("does not prepare partial-delivery recovery without Runtime support", async () => {
    const client = new FakeClient({
      steer: true,
      followUp: true,
      deliveryRecovery: false,
    });
    const controller = terminalController(client, "session_recent");
    await controller.initialize();

    expect(controller.prepareDeliveryRecovery()).toBeUndefined();
    expect(controller.getSnapshot().deliveryRecoveryPrepared).toBeFalse();
    expect(controller.getSnapshot().diagnostic)
      .toContain("does not advertise partial-delivery recovery");
    expect(client.runStarts).toHaveLength(0);
  });

  test("lists, selects, and revokes Runtime-owned workspace permissions", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();

    await controller.openApprovalGrants();
    expect(client.grantLists).toEqual([{ sessionId: "session_recent" }]);
    expect(controller.getSnapshot().approvalGrants?.grants).toHaveLength(2);

    controller.moveApprovalGrantSelection(1);
    expect(await controller.revokeSelectedApprovalGrant()).toBeTrue();
    expect(client.grantRevocations).toEqual([{
      sessionId: "session_recent",
      scopeId: "grant_22222222222222222222222222222222",
    }]);
    expect(controller.getSnapshot().approvalGrants?.grants.map(
      (grant) => grant.scopeId,
    )).toEqual(["grant_11111111111111111111111111111111"]);
    expect(controller.getSnapshot().diagnostic).toContain("Revoked workspace permission");

    controller.closeApprovalGrants();
    expect(controller.getSnapshot().approvalGrants).toBeUndefined();
  });
});

describe("TerminalController canonical completion", () => {
  for (const fixture of [
    { name: "unknown model outcome", termination: "MODEL_OUTCOME_UNKNOWN", status: "UNKNOWN", incomplete: true },
    { name: "cancelled committed input", termination: "CANCELLED", status: "CANCELLED", incomplete: true },
    { name: "completed task", termination: "COMPLETED", status: "COMPLETED", incomplete: false },
    { name: "answered task", termination: "COMPLETED", status: "ANSWERED", incomplete: false },
    { name: "completed runtime with unknown delivery", termination: "COMPLETED", status: "UNKNOWN", incomplete: false },
  ] as const) {
    test("uses committed Session completion after " + fixture.name, async () => {
      const facts = new FakeClient();
      const responses = new PassThrough();
      const emptyDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
      const send = (frame: unknown): void => {
        responses.write(Buffer.from(JSON.stringify(frame) + "\n", "utf8"));
      };
      const sendEvent = (event: AppEvent): void => {
        send({
          jsonrpc: "2.0", method: "run/event",
          params: { ...event, eventId: `event-${event.runId || "runtime"}-${event.sequence}` },
        });
      };
      const client = new LongoAppClient({
        readable: responses,
        async write(bytes) {
          const request = JSON.parse(new TextDecoder().decode(bytes)) as {
            id: number;
            method: string;
            params: Record<string, unknown>;
          };
          const respond = (result: unknown): void => {
            send({ jsonrpc: "2.0", id: request.id, result });
          };
          if (request.method === "initialize") {
            const initialized = await facts.initialize();
            respond({ ...initialized.result, lifecycle: "multi-task-process" });
            sendEvent(initialized.event);
          } else if (request.method === "session/authority") {
            respond(await facts.request(request.method));
          } else if (request.method === "session/lineage") {
            respond(await facts.sessionLineage(request.params as unknown as SessionLineageParams));
          } else if (request.method === "session/transcript") {
            const params = request.params as unknown as SessionTranscriptParams;
            const page = await facts.readSessionTranscript(params);
            const items = page.items.slice(-params.maxItems);
            const hasMore = items.length < page.items.length;
            respond({ ...page, items, hasMore, nextBeforeSequence: hasMore ? items[0]!.sequence : 0 });
          } else if (request.method === "run/start") {
            const started = await facts.startRun(request.params as unknown as RunStartParams);
            facts.incomplete = fixture.incomplete;
            respond(started);
            const sessionId = String(request.params.sessionId);
            sendEvent({
              ...appEvent(1, "run/started", started.runId),
              sessionId,
              authoritative: false,
              data: { state: "RUNNING" },
            });
            sendEvent({
              ...appEvent(2, "assistant/final", started.runId),
              sessionId,
              data: { characters: 0, chunks: 0, sha256: emptyDigest },
            });
            sendEvent({
              ...appEvent(3, fixture.termination === "COMPLETED" ? "run/completed" : "run/failed", started.runId),
              sessionId,
              data: {
                ...terminalData(),
                status: fixture.status,
                reasonCode: "code." + fixture.status.toLowerCase(),
                runtimeTermination: fixture.termination,
                finalTextSha256: emptyDigest,
                finalTextCharacters: 0,
                finalTextChunks: 0,
                ...(fixture.status === "ANSWERED" ? {
                  changeCount: 0,
                  verification: {
                    required: false, relation: "NONE", kind: "NONE",
                    commandDigest: "", workspaceDigest: "", currentWorkspaceDigest: "",
                    scopeComplete: true, evidenceComplete: true, admitted: false, attempts: [],
                  },
                } : {}),
              },
            });
          } else if (request.method === "workspace/diff") {
            const page = await facts.readWorkspaceDiff(request.params as unknown as WorkspaceDiffParams);
            respond(fixture.status === "ANSWERED" ? { ...page, entries: [], totalEntries: 0 } : page);
          } else if (request.method === "session/recover") {
            respond(await facts.recoverSession(request.params as unknown as SessionRecoverParams));
          } else {
            throw new Error("Unexpected completion fixture method: " + request.method);
          }
        },
        async close() {
          responses.end();
          return { code: 0, signal: null };
        },
      }, { clientVersion: "terminal-completion-test" });
      const controller = new TerminalController(client, {
        actor: "terminal-test",
        sessionId: "session_recent",
      });
      try {
        await controller.initialize();
        expect(controller.getSnapshot().sessionCompletion).toBe("COMPLETED");
        const delivery = fixture.name === "completed task" ? "workspace-change" : undefined;
        expect(await controller.start("Continue the committed task", delivery)).toBeTrue();
        expect(facts.runStarts[0]?.metadata["code.delivery"]).toBe(delivery);
        const terminal = await client.waitForTerminal("run-1");
        expect(terminal.finalText).toBe("");
        expect(terminal.event.data.runtimeTermination).toBe(fixture.termination);
        const snapshot = await controller.waitForTerminal();
        expect(snapshot.phase).toBe("ready");
        expect(snapshot.sessionCompletion).toBe(fixture.incomplete ? "INCOMPLETE" : "COMPLETED");
        const recovery = await controller.recoverSession();
        if (fixture.incomplete) {
          expect(recovery).toContain("interrupted");
          expect(facts.recoveries).toHaveLength(1);
          expect(facts.recoveries[0]?.sourceSessionId).toBe("session_recent");
          expect(controller.getSnapshot().recoveryPrepared).toBeTrue();
        } else {
          expect(recovery).toBeUndefined();
          expect(facts.recoveries).toHaveLength(0);
        }
      } finally {
        await client.close();
      }
    });
  }
});

describe("TerminalController late presentation replies", () => {
  test.each(["recent", "picker", "lineage", "grants"] as const)(
    "keeps a newly started Run active after a delayed %s reply", async (operation) => {
      const client = new FakeClient();
      const controller = terminalController(client, "session_recent");
      await controller.initialize();
      let release!: () => void;
      const waiting = new Promise<void>((resolve) => { release = resolve; });
      const list = client.listSessions.bind(client);
      const lineage = client.sessionLineage.bind(client);
      const grants = client.listApprovalGrants.bind(client);
      client.listSessions = async (params) => { await waiting; return list(params); };
      client.sessionLineage = async (params) => { await waiting; return lineage(params); };
      client.listApprovalGrants = async (params) => { await waiting; return grants(params); };
      const pending = operation === "recent" ? controller.continueMostRecent()
        : operation === "picker" ? controller.openSessionPicker()
        : operation === "lineage" ? controller.openSessionLineage()
        : controller.openApprovalGrants();
      expect(await controller.start("Keep the current task visible")).toBeTrue();
      release();
      await pending;
      const snapshot = controller.getSnapshot();
      expect(snapshot).toMatchObject({
        phase: "running", sessionId: "session_recent", runId: "run-1",
      });
      expect(snapshot.sessionPicker).toBeUndefined();
      expect(snapshot.approvalGrants).toBeUndefined();
      expect(snapshot.conversation.at(-1)?.content).toBe("Keep the current task visible");
    },
  );

  test("keeps a new task running when the startup recent-session query is refused", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    let refuse!: () => void;
    client.listSessions = () => new Promise((_, reject) => {
      refuse = () => reject(new AppRemoteError(
        "recent", -32603, "protocol.internal-error", "Session directory read unavailable",
      ));
    });
    const pending = controller.continueMostRecent();
    expect(await controller.start("Keep the current task visible")).toBeTrue();
    refuse();

    expect(await pending).toBeFalse();
    expect(controller.getSnapshot()).toMatchObject({
      phase: "running", sessionId: "session_recent", runId: "run-1",
    });
    expect(controller.getSnapshot().conversation.at(-1)?.content).toBe("Keep the current task visible");
  });

  test("keeps the picker opened while startup discovery was waiting", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_new");
    await controller.initialize();
    const list = client.listSessions.bind(client);
    let release!: () => void;
    let calls = 0;
    client.listSessions = async params => {
      if (calls++ === 0) await new Promise<void>(resolve => { release = resolve; });
      return list(params);
    };
    const pending = controller.continueMostRecent();
    await controller.openSessionPicker("workspace");
    const selected = controller.getSnapshot();
    release();

    expect(await pending).toBeFalse();
    expect(controller.getSnapshot()).toBe(selected);
    expect(selected.sessionPicker?.query).toBe("workspace");
  });

  test("reports a failed transcript read after startup selects the current Session", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_new");
    await controller.initialize();
    client.readSessionTranscript = async () => {
      throw new AppRemoteError("history", -32603, "protocol.internal-error", "Current history unavailable");
    };
    await expect(controller.continueMostRecent()).rejects.toThrow("Current history unavailable");
    expect(controller.getSnapshot().sessionId).toBe("session_recent");
    expect(controller.getSnapshot().phase).toBe("failed");
  });

  test("does not reopen the old Session picker after a new Session is selected", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    let release!: () => void;
    const waiting = new Promise<void>((resolve) => { release = resolve; });
    const list = client.listSessions.bind(client);
    client.listSessions = async (params) => { await waiting; return list(params); };
    const pending = controller.openSessionPicker();
    expect(controller.newSession()).toBeTrue();
    const selected = controller.getSnapshot().sessionId;
    release();
    await pending;
    expect(controller.getSnapshot().sessionId).toBe(selected);
    expect(controller.getSnapshot().sessionPicker).toBeUndefined();
  });

  test("does not replace live task content with a delayed historical transcript", async () => {
    const client = new FakeClient();
    const controller = terminalController(client, "session_recent");
    await controller.initialize();
    let release!: () => void;
    const waiting = new Promise<void>((resolve) => { release = resolve; });
    const read = client.readSessionTranscript.bind(client);
    client.readSessionTranscript = async (params) => { await waiting; return read(params); };
    const pending = controller.refreshSessionTranscript();
    expect(await controller.start("Keep the live draft")).toBeTrue();
    release();
    expect(await pending).toBeFalse();
    expect(controller.getSnapshot()).toMatchObject({
      phase: "running", sessionId: "session_recent", runId: "run-1",
    });
    expect(controller.getSnapshot().conversation.at(-1)?.content).toBe("Keep the live draft");
  });
});

test("unconfirmed process exit fails terminal shutdown", async () => {
  for (const exit of [{ code: 2, signal: null }, { code: null, signal: "SIGTERM" }]) {
    const client = Object.assign(new FakeClient(), {
      async shutdown() { return { exit }; }, async close() { return exit; },
    });
    const controller = terminalController(client);
    await controller.initialize();
    await expect(controller.close()).rejects.toThrow("Runtime shutdown failed");
  }
});

function terminalController(client: FakeClient, sessionId = ""): TerminalController {
  return new TerminalController(client as unknown as LongoAppClient, {
    actor: "terminal-test",
    sessionId,
  });
}

class FakeClient {
  catalogWorkspace = "";
  searchProjectTasks(_params: ProjectTaskSearchParams): Promise<ProjectTaskSearchResult> {
    throw new Error("Unexpected project task search");
  }
  readonly steering: RunTextControlParams[] = [];
  readonly followUps: RunTextControlParams[] = [];
  readonly runStarts: RunStartParams[] = [];
  readonly forks: SessionForkParams[] = [];
  readonly recoveries: SessionRecoverParams[] = [];
  readonly diffReads: WorkspaceDiffParams[] = [];
  readonly artifactReads: ArtifactReadParams[] = [];
  readonly grantLists: ApprovalGrantListParams[] = [];
  readonly grantRevocations: ApprovalGrantRevokeParams[] = [];
  incomplete = false;
  steerFailuresRemaining = 0;
  steerAcknowledgement: RunInputReceipt = {
    accepted: true,
    reason: "accepted",
    inputId: "msg_accepted_steer",
    placement: "STEERING",
  };
  private readonly lineageCapability: boolean;
  private readonly transcriptCapability: boolean;
  private readonly steerCapability: boolean;
  private readonly followUpCapability: boolean;
  private readonly deliveryRecoveryCapability: boolean;
  private readonly autoComplete: boolean;

  constructor(capabilities: {
    readonly steer: boolean;
    readonly followUp: boolean;
    readonly deliveryRecovery?: boolean;
    readonly sessionLineage?: boolean;
    readonly sessionTranscript?: boolean;
  } = {
    steer: true,
    followUp: true,
  }, autoComplete = false) {
    this.lineageCapability = capabilities.sessionLineage ?? true;
    this.transcriptCapability = capabilities.sessionTranscript ?? true;
    this.steerCapability = capabilities.steer;
    this.followUpCapability = capabilities.followUp;
    this.deliveryRecoveryCapability = capabilities.deliveryRecovery ?? true;
    this.autoComplete = autoComplete;
  }

  onEvent(): () => void {
    return () => undefined;
  }

  request(method: string): Promise<SessionAuthorityInfo> {
    if (method !== "session/authority") throw new Error("Unexpected local authority request: " + method);
    return Promise.resolve({ available: false, mode: "UNAVAILABLE", intentVersion: "", defaultCreateRequest: {} });
  }

  initialize(): Promise<{ readonly result: InitializeResult; readonly event: AppEvent }> {
    return Promise.resolve({
      result: {
        protocolVersion: "2",
        runtimeVersion: "test-runtime",
        lifecycle: "INITIALIZED",
        retainedRunIds: [],
        negotiated: {
          assistantDeltas: true,
          approvalRequests: true,
          questionRequests: false,
          artifactRanges: true,
          workspaceDiffPages: true,
        },
      capabilities: {
        assistantDeltas: true,
        approvalRequests: true,
        questionRequests: false,
          planRuns: true,
          artifactRanges: true,
          workspaceDiffPages: true,
          projectCatalog: true,
          sessionList: true,
          sessionRename: true,
          sessionArchive: true,
          sessionDelete: true,
          sessionLineage: this.lineageCapability,
          sessionFork: true,
          sessionModelProfileFork: true,
          sessionHistoricalFork: true,
          sessionRecovery: true,
          deliveryRecovery: this.deliveryRecoveryCapability,
          sessionTranscript: this.transcriptCapability,
          sessionInputs: true,
          sessionRunEvidence: true,
          productState: false,
          taskBrief: false,
          gitDelivery: false,
          workspaceChangeRevert: false,
          productArtifacts: false,
          workspaceReferences: false,
          workspaceFilePreview: false,
          agentSkills: false,
          providerStatus: false,
          managedWorktrees: false,
          interactiveTerminals: false,
          steer: this.steerCapability,
          followUp: this.followUpCapability,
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
          available: Boolean(this.catalogWorkspace),
          workspaceName: "",
          workspacePath: this.catalogWorkspace,
          repository: false,
          repositoryRoot: "",
          branch: "",
          dirtyKnown: false,
          dirty: false,
          provider: "",
          model: "",
          reasoningEffort: "",
          defaultModelProfileId: "",
          modelProfiles: [],
        },
      },
      event: appEvent(1, "initialized", ""),
    });
  }

  listSessions(params: SessionListParams): Promise<SessionListResult> {
    const sessions = [{
      sessionId: "session_recent",
      title: "Fix the protocol",
      updatedAt: "2026-08-09T11:00:00Z",
      messageCount: 4,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "max",
      maxOutputTokens: 131_072,
      completion: this.incomplete ? "INCOMPLETE" as const : "COMPLETED" as const,
      continuation: this.incomplete ? "RECOVERY_REQUIRED" as const : "NORMAL" as const,
      forkedFromSessionId: "session_older",
      forkedFromVersion: 2,
      taskOutcome: this.incomplete ? "INCOMPLETE" as const : "CHANGES_READY" as const,
      executionEnvironment: "LOCAL" as const,
    }, {
      sessionId: "session_older",
      title: "Inspect the workspace",
      updatedAt: "2026-08-09T10:00:00Z",
      messageCount: 2,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "high",
      maxOutputTokens: 65_536,
      completion: "COMPLETED" as const,
      continuation: "NORMAL" as const,
      forkedFromSessionId: "",
      forkedFromVersion: 0,
      taskOutcome: "CHANGES_READY" as const,
      executionEnvironment: "LOCAL" as const,
    }].slice(0, params.limit);
    return Promise.resolve({ sessions, nextCursor: "", totalSessions: sessions.length });
  }

  sessionLineage(params: SessionLineageParams): Promise<SessionLineageResult> {
    if (params.sessionId !== "session_recent"
      && params.sessionId !== "session_older") {
      return Promise.resolve({
        found: false,
        selectedSessionId: params.sessionId,
        rootSessionId: "",
        totalSessions: 0,
        truncated: false,
        sessions: [],
      });
    }
    const sessions = [{
      sessionId: "session_older",
      title: "Inspect the workspace",
      updatedAt: "2026-08-09T10:00:00Z",
      messageCount: 2,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "high",
      maxOutputTokens: 65_536,
      completion: "COMPLETED" as const,
      continuation: "NORMAL" as const,
      forkedFromSessionId: "",
      forkedFromVersion: 0,
      taskOutcome: "CHANGES_READY" as const,
      executionEnvironment: "LOCAL" as const,
    }, {
      sessionId: "session_recent",
      title: "Fix the protocol",
      updatedAt: "2026-08-09T11:00:00Z",
      messageCount: 4,
      provider: "deepseek",
      model: "deepseek-v4-pro",
      reasoningEffort: "max",
      maxOutputTokens: 131_072,
      completion: "COMPLETED" as const,
      continuation: "NORMAL" as const,
      forkedFromSessionId: "session_older",
      forkedFromVersion: 2,
      taskOutcome: "CHANGES_READY" as const,
      executionEnvironment: "LOCAL" as const,
    }];
    return Promise.resolve({
      found: true,
      selectedSessionId: params.sessionId,
      rootSessionId: "session_older",
      totalSessions: 2,
      truncated: false,
      sessions: sessions.slice(0, params.limit),
    });
  }

  forkSession(params: SessionForkParams): Promise<SessionForkResult> {
    this.forks.push(params);
    return Promise.resolve({
      sourceSessionId: params.sourceSessionId,
      targetSessionId: params.targetSessionId,
      sourceVersion: 4,
      provider: "deepseek",
      model: params.modelProfile === "CURRENT"
        ? "deepseek-v4-flash"
        : "deepseek-v4-pro",
      reasoningEffort: params.modelProfile === "CURRENT" ? "high" : "max",
      maxOutputTokens: params.modelProfile === "CURRENT" ? 65_536 : 131_072,
      createdAt: "2026-08-09T12:00:00Z",
    });
  }

  recoverSession(params: SessionRecoverParams): Promise<SessionForkResult> {
    this.recoveries.push(params);
    return Promise.resolve({
      sourceSessionId: params.sourceSessionId,
      targetSessionId: params.targetSessionId,
      sourceVersion: 5,
      provider: "deepseek",
      model: params.modelProfile === "CURRENT"
        ? "deepseek-v4-flash"
        : "deepseek-v4-pro",
      reasoningEffort: params.modelProfile === "CURRENT" ? "high" : "max",
      maxOutputTokens: params.modelProfile === "CURRENT" ? 65_536 : 131_072,
      createdAt: "2026-08-11T00:00:00Z",
    });
  }

  readSessionTranscript(
    params: SessionTranscriptParams,
  ): Promise<SessionTranscriptResult> {
    if (params.sessionId !== "session_recent"
      && params.sessionId !== "session_older"
      && !this.runStarts.some(start => start.sessionId === params.sessionId)
      && !this.forks.some((fork) => fork.targetSessionId === params.sessionId)
      && !this.recoveries.some(
        (recovery) => recovery.targetSessionId === params.sessionId,
      )) {
      return Promise.resolve({
        sessionId: params.sessionId,
        found: false,
        snapshotVersion: 0,
        beforeSequence: 0,
        items: [],
        hasMore: false,
        nextBeforeSequence: 0,
      });
    }
    const incomplete = this.incomplete
      && params.sessionId !== "session_older";
    return Promise.resolve({
      sessionId: params.sessionId,
      found: true,
      snapshotVersion: incomplete ? 5 : 4,
      beforeSequence: incomplete ? 6 : 5,
      items: [{
        sequence: 1,
        runId: `${params.sessionId}-run-1`,
        messageId: `${params.sessionId}-user`,
        role: "USER",
        content: "Original committed prompt",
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
        createdAt: "2026-08-09T10:00:00Z",
      }, {
        sequence: 4,
        runId: `${params.sessionId}-run-1`,
        messageId: `${params.sessionId}-assistant`,
        role: "ASSISTANT",
        content: "Original committed answer",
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
        createdAt: "2026-08-09T10:00:03Z",
      }, ...(incomplete ? [{
        sequence: 5,
        runId: `${params.sessionId}-run-2`,
        messageId: `${params.sessionId}-interrupted-user`,
        role: "USER" as const,
        content: "Interrupted task prompt",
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
        createdAt: "2026-08-09T10:00:04Z",
      }] : [])],
      hasMore: false,
      nextBeforeSequence: 0,
    });
  }

  startRun(params: RunStartParams): Promise<RunStartedResult> {
    this.runStarts.push(params);
    return Promise.resolve({
      runId: `run-${this.runStarts.length}`,
      inputId: params.inputId,
      outcome: "STARTED",
    });
  }

  cancelRun(_params: RunCancelParams): Promise<Acknowledgement> {
    return Promise.resolve({ accepted: true, reason: "Cancellation requested" });
  }

  waitForTerminal(runId: string): Promise<TerminalRunEventProjector> {
    if (!this.autoComplete) return new Promise(() => undefined);
    const number = Number(runId.slice("run-".length));
    return Promise.resolve({
      event: {
        ...appEvent(1, "run/completed", runId),
        sessionId: this.runStarts[number - 1]?.sessionId ?? "session-sequential",
        authoritative: true,
        data: terminalData(),
      },
      finalText: `verified answer ${number}`,
    });
  }

  readWorkspaceDiff(params: WorkspaceDiffParams): Promise<WorkspaceDiffResult> {
    this.diffReads.push(params);
    return Promise.resolve({
      snapshotId: "diff-fixture",
      runId: params.runId,
      cursor: params.cursor,
      entries: [{
        path: "src/Main.java",
        baselineDigest: "b".repeat(64),
        digest: "a".repeat(64),
        additions: -1,
        deletions: -1,
        patchUri: "",
        patchDigest: "",
        patchBytes: 0,
        patchAvailable: false,
        unavailableReasonCode: "diff.patch-unavailable",
        unavailableReason: "fixture patch unavailable",
      }],
      nextCursor: -1,
      totalEntries: 1,
      truncated: false,
    });
  }

  readArtifact(params: ArtifactReadParams): Promise<ArtifactPageResult> {
    this.artifactReads.push(params);
    const bytes = Buffer.from("start € end\n", "utf8");
    const maximumEnd = params.offset === 0 ? 7 : bytes.length;
    const end = Math.min(bytes.length, maximumEnd, params.offset + params.maxBytes);
    return Promise.resolve({
      uri: params.uri,
      digest: "d".repeat(64),
      totalBytes: bytes.length,
      offset: params.offset,
      encoding: "base64",
      data: bytes.subarray(params.offset, end).toString("base64"),
      endOfArtifact: end === bytes.length,
    });
  }

  listApprovalGrants(
    params: ApprovalGrantListParams,
  ): Promise<ApprovalGrantListResult> {
    this.grantLists.push(params);
    return Promise.resolve({
      sessionId: params.sessionId,
      grants: [{
        scopeId: "grant_11111111111111111111111111111111",
        kind: "TOOL",
        label: "all apply_patch calls",
        actor: "terminal-test",
        grantedAt: "2026-08-11T01:00:00Z",
        lifetime: "RUNTIME_SESSION",
      }, {
        scopeId: "grant_22222222222222222222222222222222",
        kind: "EXACT_CALL",
        label: "run_command with exact arguments sha256=abc",
        actor: "terminal-test",
        grantedAt: "2026-08-11T01:01:00Z",
        lifetime: "PROJECT",
      }],
    });
  }

  revokeApprovalGrant(
    params: ApprovalGrantRevokeParams,
  ): Promise<ApprovalGrantRevokeResult> {
    this.grantRevocations.push(params);
    return Promise.resolve({ ...params, revoked: true });
  }

  steer(params: RunTextControlParams): Promise<RunInputReceipt> {
    this.steering.push(params);
    if (this.steerFailuresRemaining > 0) {
      this.steerFailuresRemaining--;
      return Promise.reject(new Error("transport response was lost"));
    }
    return Promise.resolve({
      ...this.steerAcknowledgement,
      inputId: params.inputId,
    });
  }

  followUp(params: RunTextControlParams): Promise<RunInputReceipt> {
    this.followUps.push(params);
    return Promise.resolve({
      accepted: true,
      reason: "queued",
      inputId: params.inputId,
      placement: "FOLLOW_UP",
    });
  }
}

function terminalData(): AppEvent["data"] {
  return {
    status: "COMPLETED",
    reasonCode: "code.completed",
    explanation: "Current changes have current verification",
    runtimeTermination: "COMPLETED",
    eventProjectionComplete: true,
    changeCount: 1,
    changeEvidenceTruncated: false,
    verification: {
      required: true,
      relation: "CURRENT",
      kind: "MAVEN",
      commandDigest: "b".repeat(64),
      workspaceDigest: "c".repeat(64),
      currentWorkspaceDigest: "c".repeat(64),
      scopeComplete: true,
      evidenceComplete: true,
      admitted: true,
      attempts: [{
        toolCallId: "tool-check-1",
        command: "./mvnw -q test",
        commandTruncated: false,
        outcome: "PASSED",
        exitCodeKnown: true,
        exitCode: 0,
        durationMillis: 4_820,
        kind: "MAVEN",
        commandDigest: "b".repeat(64),
        reasonCode: "VERIFICATION_PASSED",
        explanation: "The command completed successfully",
        artifactUris: ["artifact://0123456789abcdef0123456789abcdef"],
      }],
    },
    execution: {
      workspaceAuthority: "WORKSPACE_WRITE",
      commandOccurrences: [{
        mechanism: "HOST_PROCESS",
        boundary: "UNCONFINED",
      }],
      complete: true,
    },
    artifacts: [{
      uri: "artifact://0123456789abcdef0123456789abcdef",
      stream: "stdout",
      toolCallId: "command-1",
      digest: "d".repeat(64),
      sizeBytes: Buffer.byteLength("start € end\n", "utf8"),
      truncated: false,
    }],
    approvalReceipts: [],
    usage: {
      inputTokens: "120",
      outputTokens: "40",
      cost: "0.0012",
      inputTokensReported: true,
      outputTokensReported: true,
      costReported: true,
      complete: true,
    },
  };
}

function appEvent(sequence: number, type: string, runId: string): AppEvent {
  return {
    schemaVersion: 1,
    eventId: `event-${sequence}`,
    sessionId: "",
    runId,
    turnId: "",
    toolCallId: "",
    sequence,
    occurredAt: "2026-08-09T10:00:00Z",
    type,
    authoritative: true,
    data: {},
  };
}
