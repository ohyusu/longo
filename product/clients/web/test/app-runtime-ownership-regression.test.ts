import { createElement } from "react";
import { act, cleanup, render } from "@testing-library/react";
import { resolvePlatformBridge } from "@/platform/platform-bridge";
import { Workbench } from "@/product/shell/workbench";
import { ProjectionProvider } from "@/projection/react/projection-context";
import { sessionNavigationId, writeSessionNavigation } from "@/app/navigation/session-navigation";
import { afterEach, beforeEach, expect, test, vi } from "vitest";
import {
  AppRemoteError,
  DEFAULT_CLIENT_CAPABILITIES,
  type AppByteTransport,
  type InitializeResult,
  type GitDeliveryPreviewResult,
  type GitPushParams,
  type GitPushPreviewResult,
  type GitPushResult,
  type GitPullRequestParams,
  type GitPullRequestPreviewResult,
  type GitPullRequestResult,
  type SessionOpenResult,
  type SessionSummary,
  type TaskBriefReadResult,
  type TransportExit,
} from "@ohyusu/longo-app-client/client";
import { bindComposerAdmission } from "@/app/bootstrap/prepared-composer-admission";
import { createDefaultProductState } from "@/product/state/product-state";
import { createAppRuntime } from "./runtime-fixtures/create-legacy-runtime";
import { AppWebSocketTransport } from "@/transport/app-websocket-transport";

beforeEach(() => {
  vi.stubEnv("DEV", false);
  window.sessionStorage.clear();
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
  window.sessionStorage.clear();
});

for (const failingMethod of ["initialize", "session/list"] as const) {
  test(`failed startup closes its transport and reader after ${failingMethod} rejects`, async () => {
    const transport = installTransport(failingMethod);
    try {
      const failure = await bounded(createAppRuntime({ host: "browser" })).catch((cause: unknown) => cause);
      expect(failure).toBeInstanceOf(AppRemoteError);
      expect(failure).toMatchObject({
        reasonCode: "protocol.internal-error",
        message: "retained startup failure",
      });
      expect(transport.requests).toEqual(failingMethod === "initialize"
        ? ["runtime/attach", "initialize"] : ["runtime/attach", "initialize", "session/list"]);
      expect(transport.closeCalls).toBe(1);
      await bounded(transport.readerExited.promise);
    } finally {
      await releaseFixture(transport);
    }
  });
}

test("startup keeps the remote failure when transport cleanup also rejects", async () => {
  const transport = installTransport("session/list", true);
  try {
    const failure = await bounded(createAppRuntime({ host: "browser" })).catch((cause: unknown) => cause);
    expect(failure).toBeInstanceOf(AppRemoteError);
    expect(failure).toMatchObject({
      reasonCode: "protocol.internal-error",
      message: "retained startup failure",
    });
    expect(transport.closeCalls).toBe(1);
    await bounded(transport.readerExited.promise);
  } finally {
    await releaseFixture(transport);
  }
});

test("successful startup hands over a live runtime without closing its transport", async () => {
  const transport = installTransport();
  try {
    const runtime = await bounded(createAppRuntime({ host: "browser" }));
    expect(transport.requests).toEqual(["runtime/attach", "initialize", "session/list"]);
    expect(transport.closeCalls).toBe(0);
    expect(transport.closed).toBe(false);
    expect(runtime.projection.getSnapshot().connection.status).toBe("ready");
    expect(await bounded(runtime.actions.loadMoreSessions(false))).toBe(false);
  } finally {
    await releaseFixture(transport);
  }
});

type DirectoryPage = { sessions: SessionSummary[]; nextCursor: string; totalSessions: number };

test.each([
  { operation: "archive", outcome: "fallback-first" }, { operation: "archive", outcome: "target-first" },
  { operation: "delete", outcome: "fallback-first" }, { operation: "delete", outcome: "target-first" },
  { operation: "archive", outcome: "target-fails" }, { operation: "delete", outcome: "target-fails" },
  { operation: "archive", outcome: "fallback-fails" }, { operation: "delete", outcome: "fallback-fails" },
] as const)("a late $operation preserves newer task navigation ($outcome)", async ({ operation, outcome }) => {
  const lateFallback = outcome === "target-first" || outcome === "fallback-fails";
  const transport = installTransport(undefined, false, true, 3);
  const initialized = initializationResult(true);
  transport.results.set("runtime/attach", {
    ...initialized, capabilities: { ...initialized.capabilities, sessionArchive: true, sessionDelete: true },
  });
  const source = session();
  const fallback = { ...source, sessionId: "session-fallback", title: "Default fallback", updatedAt: "2026-10-27T00:00:00Z" };
  const target = { ...source, sessionId: "session-chosen", title: "Chosen task", updatedAt: "2026-10-26T00:00:00Z" };
  const mutationStarted = deferred<void>();
  const releaseMutation = deferred<void>();
  const openingStarted = deferred<void>();
  const releaseOpening = deferred<void>();
  const fallbackStarted = deferred<void>();
  const releaseFallback = deferred<void>();
  let removal: Promise<boolean> | undefined;
  let selection: Promise<boolean> | undefined;
  let removed = false;
  const write = transport.write.bind(transport);
  vi.spyOn(transport, "write").mockImplementation(async bytes => {
    const { id, method, params } = JSON.parse(new TextDecoder().decode(bytes)) as WireRequest;
    if (method === `session/${operation}`) {
      mutationStarted.resolve();
      void releaseMutation.promise.then(() => {
        removed = true;
        transport.results.set(method, operation === "archive"
          ? { sessionId: source.sessionId, found: true, archived: true }
          : { sessionId: source.sessionId, deleted: true, cleanupPending: false });
        return write(bytes);
      });
      return;
    }
    if (method === "session/list") {
      const sessions = params.archived ? removed && operation === "archive" ? [source] : []
        : removed ? [fallback, target] : [source, fallback, target];
      transport.results.set(method, { sessions, nextCursor: "", totalSessions: sessions.length });
    }
    if (method === "session/open" && params.sessionId === target.sessionId) {
      openingStarted.resolve();
      void releaseOpening.promise.then(() => outcome === "target-fails" ? transport.rejectRequest(id) : write(bytes));
      return;
    }
    if (method === "session/open" && params.sessionId === fallback.sessionId && lateFallback) {
      fallbackStarted.resolve();
      void releaseFallback.promise.then(() => outcome === "fallback-fails" ? transport.rejectRequest(id) : write(bytes));
      return;
    }
    if (method === "session/transcript" && (outcome === "target-fails" && params.sessionId === target.sessionId
      || outcome === "fallback-fails" && params.sessionId === fallback.sessionId)) return transport.rejectRequest(id);
    return write(bytes);
  });
  try {
    const runtime = await bounded(createAppRuntime({ host: "browser" }));
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(source.sessionId);
    removal = operation === "archive"
      ? runtime.actions.archiveSession!(source.sessionId, true) : runtime.actions.deleteSession!(source.sessionId);
    await bounded(mutationStarted.promise);
    selection = runtime.actions.selectSession(target.sessionId);
    await bounded(openingStarted.promise);
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(source.sessionId);
    releaseMutation.resolve();
    if (lateFallback) await bounded(fallbackStarted.promise);
    else expect(await bounded(removal)).toBe(true);
    releaseOpening.resolve();
    expect(await bounded(selection)).toBe(outcome !== "target-fails");
    releaseFallback.resolve();
    expect(await bounded(removal)).toBe(true);
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(outcome === "target-fails" ? fallback.sessionId : target.sessionId);
    expect(await runtime.actions.loadEarlierSessionHistory!()).toEqual({ hasMore: false });
  } finally {
    releaseMutation.resolve();
    releaseOpening.resolve();
    releaseFallback.resolve();
    await Promise.allSettled([removal, selection]);
    await releaseFixture(transport);
  }
});

function pagedNavigationFixture(nextPage?: () => Promise<DirectoryPage>) {
  const transport = installTransport(undefined, false, true, 3);
  const initialized = initializationResult(true);
  transport.results.set("runtime/attach", {
    ...initialized, capabilities: { ...initialized.capabilities, maxSessionListEntries: 1, sessionRename: true },
  });
  const first = session();
  const later = { ...first, sessionId: "session-next-page", title: "Older task", updatedAt: "2026-10-27T00:00:00Z" };
  const last = { sessions: [later], nextCursor: "", totalSessions: 2 };
  const pageReads: string[] = [];
  const opens: string[] = [];
  const write = transport.write.bind(transport);
  vi.spyOn(transport, "write").mockImplementation(async (bytes) => {
    const { method, params } = JSON.parse(new TextDecoder().decode(bytes)) as WireRequest;
    if (method === "session/list") {
      expect(params.archived).toBe(false);
      expect(params.limit).toBe(1);
      const cursor = String(params.cursor);
      pageReads.push(cursor);
      if (cursor !== "" && nextPage) {
        // A delayed response does not block other requests on the multiplexed transport.
        void nextPage().then(page => { transport.results.set(method, page); return write(bytes); });
        return;
      }
      transport.results.set(method, cursor === ""
        ? { sessions: [first], nextCursor: "opaque-page-two", totalSessions: 2 } : last);
    }
    if (method === "session/open") opens.push(String(params.sessionId));
    return write(bytes);
  });
  return { transport, first, later, last, pageReads, opens };
}

test.each(["default", "first", "later", "absent"] as const)("startup resolves the active directory for %s navigation", async (kind) => {
  const { transport, first, later, pageReads, opens } = pagedNavigationFixture();
  const requested = kind === "later" ? later.sessionId : kind === "absent" ? "session-unavailable" : first.sessionId;
  const originalUrl = window.location.href;
  try {
    if (kind !== "default") window.history.replaceState(null, "", "?tab=work&session=" + requested);
    const runtime = await bounded(createAppRuntime({ host: "browser", ...(kind === "default" ? {} : { initialSessionId: requested }) }));
    const expected = { default: first.sessionId, first: first.sessionId, later: later.sessionId, absent: "" }[kind];
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(expected);
    expect(opens).toEqual(expected ? [expected] : []);
    const missing = expect.objectContaining({
      titleCopy: { key: "session.switchFailed" },
      detailCopy: { key: "notification.sessionMissing" },
    });
    if (kind === "absent") {
      expect(runtime.notices.getSnapshot()).toContainEqual(missing);
      expect(window.location.search).toBe("?tab=work");
    } else {
      expect(runtime.notices.getSnapshot()).not.toContainEqual(missing);
      if (kind !== "default") expect(sessionNavigationId()).toBe(requested);
    }
    expect(pageReads).toEqual(kind === "later" || kind === "absent" ? ["", "opaque-page-two"] : [""]);
  } finally {
    window.history.replaceState(null, "", originalUrl);
    await releaseFixture(transport);
  }
});

test("an exact search or history selection loads its directory page before opening and retaining it", async () => {
  const { transport, first, later, pageReads, opens } = pagedNavigationFixture();
  try {
    const runtime = await bounded(createAppRuntime({ host: "browser" }));
    expect(await runtime.actions.selectSession(later.sessionId)).toBe(true);
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(later.sessionId);
    expect(await runtime.actions.selectSession("session-unavailable")).toBe(false);
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(later.sessionId);
    expect(pageReads).toEqual(["", "opaque-page-two"]);
    expect(opens).toEqual([first.sessionId, later.sessionId]);
  } finally { await releaseFixture(transport); }
});

test("an older paged selection cannot replace a newer new-task navigation", async () => {
  const page = deferred<DirectoryPage>();
  const { transport, first, later, last, pageReads, opens } = pagedNavigationFixture(() => page.promise);
  try {
    const runtime = await bounded(createAppRuntime({ host: "browser" }));
    const pending = runtime.actions.selectSession(later.sessionId);
    await vi.waitFor(() => expect(pageReads).toEqual(["", "opaque-page-two"]));
    runtime.actions.newSession();
    page.resolve(last);
    expect(await bounded(pending)).toBe(false);
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe("");
    expect(opens).toEqual([first.sessionId]);
  } finally { page.resolve(last); await releaseFixture(transport); }
});

test.each(["selected", "new"] as const)("Forward retains the %s task when Back is still loading an older page", async (destination) => {
  const page = deferred<DirectoryPage>();
  const { transport, first, later, last, pageReads, opens } = pagedNavigationFixture(() => page.promise);
  const originalUrl = window.location.href;
  vi.stubGlobal("matchMedia", vi.fn(() => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() })));
  vi.stubGlobal("ResizeObserver", class { observe() {} unobserve() {} disconnect() {} });
  try {
    const runtime = await bounded(createAppRuntime({ host: "browser" }));
    const current = destination === "selected" ? first.sessionId : "";
    if (current === "") runtime.actions.newSession();
    writeSessionNavigation(later.sessionId, "replace");
    writeSessionNavigation(current, "push");
    const select = vi.spyOn(runtime.actions, "selectSession");
    render(createElement(ProjectionProvider, { store: runtime.projection, children: createElement(
      Workbench, { platform: resolvePlatformBridge(), actions: runtime.actions, notices: runtime.notices },
    ) }));
    async function traverse(direction: "back" | "forward") {
      await act(async () => {
        const restored = new Promise<void>(resolve => window.addEventListener("popstate", () => resolve(), { once: true }));
        window.history[direction]();
        await bounded(restored);
      });
    }
    await traverse("back");
    await vi.waitFor(() => expect(pageReads).toEqual(["", "opaque-page-two"]));
    await traverse("forward");
    expect(sessionNavigationId() ?? "").toBe(current);
    await act(async () => { page.resolve(last); await bounded(select.mock.results[0]!.value); });
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(current);
    expect(opens).toEqual([first.sessionId]);
  } finally {
    page.resolve(last);
    cleanup();
    vi.unstubAllGlobals();
    window.history.replaceState(null, "", originalUrl);
    await releaseFixture(transport);
  }
});

test("a refreshed active directory may legitimately issue the same opaque cursor", async () => {
  const stale = deferred<DirectoryPage>();
  let readCount = 0;
  let refreshed: DirectoryPage;
  const { transport, first, later, last, pageReads, opens } = pagedNavigationFixture(
    () => ++readCount === 1 ? stale.promise : Promise.resolve(refreshed),
  );
  refreshed = last;
  const obsolete = { ...first, sessionId: "obsolete", title: "No longer on the page" };
  try {
    const runtime = await bounded(createAppRuntime({ host: "browser" }));
    const pending = runtime.actions.selectSession(later.sessionId);
    await vi.waitFor(() => expect(pageReads).toEqual(["", "opaque-page-two"]));
    transport.results.set("session/rename", { renamed: true, sessionId: first.sessionId, title: first.title });
    expect(await bounded(runtime.actions.renameSession!(first.sessionId, first.title))).toBe(true);
    expect(pageReads).toEqual(["", "opaque-page-two", ""]);
    stale.resolve({ sessions: [obsolete], nextCursor: "", totalSessions: 2 });
    expect(await bounded(pending)).toBe(true);
    const snapshot = runtime.projection.getSnapshot();
    expect(snapshot.selectedSessionId).toBe(later.sessionId);
    expect(snapshot.sessions.map(item => item.id)).toEqual([first.sessionId, later.sessionId]);
    expect(pageReads).toEqual(["", "opaque-page-two", "", "opaque-page-two"]);
    expect(opens).toEqual([first.sessionId, later.sessionId]);
  } finally { stale.resolve(last); await releaseFixture(transport); }
});

test("a repeated catalog cursor stops an unsuccessful navigation without opening an unchecked task", async () => {
  const { transport, first, pageReads, opens } = pagedNavigationFixture(async () =>
    ({ sessions: [session()], nextCursor: "opaque-page-two", totalSessions: 2 }));
  try {
    const runtime = await bounded(createAppRuntime({ host: "browser" }));
    expect(await bounded(runtime.actions.selectSession("session-unavailable"))).toBe(false);
    expect(runtime.projection.getSnapshot().selectedSessionId).toBe(first.sessionId);
    expect(pageReads).toEqual(["", "opaque-page-two"]);
    expect(opens).toEqual([first.sessionId]);
  } finally { await releaseFixture(transport); }
});

for (const cursor of [2, 3] as const) {
  test(`same-epoch cold startup reads Host negotiation after renderer loss at cursor ${cursor}`, async () => {
    // The original Host already wrote initialize response 2 and initialized 3.
    // A crash can retain either cursor before bootstrap saves negotiation metadata.
    window.sessionStorage.setItem("compileflow.app-transport.cursor.v1", JSON.stringify({
      epoch: "E".repeat(22), cursor,
    }));
    const transport = installTransport(undefined, false, false, cursor);
    try {
      expect(window.sessionStorage.getItem("compileflow.app-client.initialization.v1")).toBeNull();
      const runtime = await bounded(createAppRuntime({ host: "browser" }));
      expect(transport.requests).toEqual(["runtime/attach", "runtime/list", "session/list"]);
      expect(runtime.projection.getSnapshot().connection.status).toBe("ready");
      expect(transport.closed).toBe(false);
      expect(transport.closeCalls).toBe(0);
      expect(window.sessionStorage.getItem("compileflow.app-client.initialization.v1")).toBeNull();
    } finally {
      await releaseFixture(transport);
    }
  });
}

test("retrying a committed start after attach keeps the live question answerable", async () => {
  const sessionId = "session-fixture", runId = "run-original", inputId = "input-original";
  const transport = installTransport(undefined, false, true, 3);
  const ready = initializationResult(true);
  transport.results.set("runtime/attach", { ...ready, capabilities: { ...ready.capabilities, productState: true } });
  transport.results.set("runtime/list", { runs: [{ sessionId, runId, lifecycle: "RUNNING" }] });
  const common = { schemaVersion: 1, sessionId, runId, turnId: "", toolCallId: "",
    occurredAt: "2026-10-28T00:00:00Z", authoritative: true };
  transport.results.set("runtime/snapshot", {
    sessionId, runId, lifecycle: "RUNNING", snapshotSequence: 2, cursor: 0, nextCursor: -1, complete: true,
    totalEvents: 2, events: [
      { ...common, sequence: 1, eventId: "start", type: "run/started", data: { messageId: inputId } },
      { ...common, sequence: 2, eventId: "question", type: "question/requested", data: {
        interactionId: "choose", question: "Which option?", options: ["A", "B"], allowFreeText: false,
        expiresAt: "2099-01-01T00:00:00Z" } },
    ],
  });
  transport.results.set("run/start", { runId, inputId, outcome: "ALREADY_COMMITTED" });
  transport.results.set("session/input/list", { sessionId, items: [] });
  transport.results.set("question/answer", { accepted: true, reason: "Answer accepted" });
  try {
    const runtime = await bounded(createAppRuntime({ host: "browser", initialSessionId: sessionId }));
    expect(runtime.projection.getSnapshot().pendingQuestions).toHaveLength(1);
    const initial = createDefaultProductState(sessionId);
    const draft = bindComposerAdmission({ ...initial.draft, parts: [{ type: "text", text: "Ask me before deciding" }] },
      inputId, sessionId, "", { method: "run/start", intent: "NORMAL", approvalPolicy: "REQUEST_APPROVAL",
        collaborationMode: "DEFAULT", transition: "", recoverySourceSessionId: "" });
    const opened = openedSession(sessionId);
    transport.results.set("session/open", { ...opened, brief: { ...opened.brief, revision: 1,
      objective: "Refreshed original task", updatedAt: common.occurredAt },
      criterionEvidence: { ...opened.criterionEvidence, briefRevision: 1 } });
    const receipt = await bounded(runtime.actions.submitComposerIntent({ type: "send", draft },
      { sessionId, modelProfileId: "", sourceState: { ...initial, draft }, retain: async (state) => state }));
    expect(receipt.outcome).toBe("accepted");
    await vi.waitFor(() => expect(runtime.projection.getSnapshot().taskBrief.objective).toBe("Refreshed original task"));
    expect(runtime.projection.getSnapshot().pendingQuestions).toHaveLength(1);
    expect(await bounded(runtime.actions.answerQuestion("choose", "A"))).toBe(true);
    expect(transport.requests.filter(method => method === "run/start")).toHaveLength(1);
    expect(transport.requests.filter(method => method === "question/answer")).toHaveLength(1);
  } finally {
    await releaseFixture(transport);
  }
});

for (const method of ["push", "reconcilePush", "createPullRequest", "reconcilePullRequest"] as const) {
  for (const settlement of ["success", "internal-error", "not-applied"] as const) {
    for (const attemptReplacement of [true, false]) {
      test(`delivery ownership: ${method} ${settlement} ${attemptReplacement ? "retains its pending owner across reopen" : "settles its original owner"}`, async () => {
        const transport = installTransport(undefined, false, true);
        try {
          const runtime = await bounded(createAppRuntime({ host: "browser" }));
          const delivery = runtime.actions.gitDelivery!;
          const kind = method === "push" || method === "reconcilePush" ? "push" : "pullRequest";
          expect(await bounded(delivery.preview("session-fixture", "run-original"))).toBe(true);
          expect(await bounded(kind === "push" ? delivery.previewPush() : delivery.previewPullRequest())).toBe(true);
          const original = runtime.projection.getSnapshot().gitDelivery[kind];
          const pending = method === "createPullRequest"
            ? delivery.createPullRequest("Exact retained title", "Exact retained body", true)
            : delivery[method]();
          const sent = await bounded(transport.heldRequest.promise);
          expect(sent.params).toEqual(kind === "push" ? {
            operationId: original.operationId, sessionId: "session-fixture", runId: "run-original",
            remote: "origin", remoteLocation: "https://example.invalid/fixture/repo.git", branch: "main",
            remoteRef: "refs/heads/main", expectedLocalOid: "4".repeat(40), expectedRemoteOid: "1".repeat(40),
            previewDigest: "a".repeat(64),
          } : {
            operationId: original.operationId, sessionId: "session-fixture", runId: "run-original",
            host: "example.invalid", repository: "fixture/repo", baseBranch: "main", headBranch: "work",
            expectedCommitOid: "4".repeat(40), expectedPreviousRequestNumber: 0,
            title: method === "createPullRequest" ? "Exact retained title" : "Retained title",
            body: method === "createPullRequest" ? "Exact retained body" : "Retained body",
            draft: method === "createPullRequest", previewDigest: "b".repeat(64),
          });
          if (attemptReplacement) {
            // Closing and reopening cannot discard the owner of a request already on the wire.
            expect(await bounded(delivery.preview("session-fixture", "run-replacement"))).toBe(false);
            expect(await bounded(kind === "push" ? delivery.previewPush() : delivery.previewPullRequest())).toBe(false);
          }
          const beforeSettlement = runtime.projection.getSnapshot().gitDelivery[kind];
          expect(beforeSettlement.preview?.runId).toBe("run-original");
          expect(beforeSettlement.operationId).toBe(original.operationId);
          expect(transport.requests.filter((name) => name === "delivery/git/preview")).toHaveLength(1);
          transport.settleHeld(settlement);
          expect(await bounded(pending)).toBe(settlement !== "internal-error");
          const current = runtime.projection.getSnapshot().gitDelivery[kind];
          expect(current.operationId).toBe(original.operationId);
          expect(current.phase).toBe(settlement === "internal-error" ? "unconfirmed" : "settled");
          if (settlement === "internal-error") {
            expect(current.result).toBeNull();
            expect(current.error).toBe("retained startup failure");
          } else {
            expect(current.result).toMatchObject({
              operationId: original.operationId, sessionId: "session-fixture", runId: "run-original",
              outcome: kind === "push"
                ? settlement === "success" ? "PUSHED" : "NOT_PUSHED"
                : settlement === "success" ? "CREATED" : "NOT_CREATED",
            });
            expect(current.error).toBe("");
          }
          // A precise success or non-application receipt releases the preview; an internal error cannot.
          const replacementAllowed = settlement !== "internal-error";
          expect(await bounded(delivery.preview("session-fixture", "run-replacement"))).toBe(replacementAllowed);
          expect(await bounded(kind === "push" ? delivery.previewPush() : delivery.previewPullRequest())).toBe(replacementAllowed);
          const afterReopen = runtime.projection.getSnapshot().gitDelivery[kind];
          if (replacementAllowed) {
            expect(afterReopen.preview?.runId).toBe("run-replacement");
            expect(afterReopen.operationId).not.toBe(original.operationId);
            expect(afterReopen.phase).toBe("ready");
            expect(afterReopen.result).toBeNull();
          } else {
            expect(afterReopen).toBe(current);
          }
          const wireMethod = {
            push: "delivery/git/push", reconcilePush: "delivery/git/push/reconcile",
            createPullRequest: "delivery/git/pull-request/create",
            reconcilePullRequest: "delivery/git/pull-request/reconcile",
          }[method];
          expect(transport.requests.filter((name) => name === wireMethod)).toHaveLength(1);
          expect(transport.closeCalls).toBe(0);
        } finally {
          await releaseFixture(transport);
        }
      });
    }
  }
}

for (const navigation of ["current", "other", "aba"] as const) {
  for (const settlement of ["success", "not-applied", "internal-error"] as const) {
    test(`Task Brief ownership: ${settlement} after ${navigation} navigation retains the original result`, async () => {
      const transport = installTransport(undefined, false, true);
      transport.taskBriefOwnership = true;
      try {
        const runtime = await bounded(createAppRuntime({ host: "browser" }));
        expect(await bounded(runtime.actions.selectSession("session-fixture"))).toBe(true);
        const original = runtime.projection.getSnapshot().taskBrief;
        expect(original.revision).toBe(1);
        const pending = runtime.actions.updateTaskBrief({ ...original, objective: "Edited original-session goal" });
        const sent = await bounded(transport.heldRequest.promise);
        expect(sent.method).toBe("task/brief/update");
        expect(sent.params).toMatchObject({ sessionId: "session-fixture", expectedRevision: 1,
          objective: "Edited original-session goal" });
        if (navigation !== "current") {
          expect(await bounded(runtime.actions.selectSession("session-other"))).toBe(true);
          if (navigation === "aba") expect(await bounded(runtime.actions.selectSession("session-fixture"))).toBe(true);
        }
        const notices = runtime.notices.getSnapshot();
        transport.settleHeld(settlement);
        expect(await bounded(pending)).toBe(settlement === "success");
        if (navigation !== "current" || settlement === "success") {
          expect(runtime.notices.getSnapshot()).toBe(notices);
        } else {
          expect(runtime.notices.getSnapshot()).toEqual(expect.arrayContaining([
            expect.objectContaining({ titleCopy: { key: settlement === "not-applied"
              ? "notification.taskBriefConflict" : "notification.taskBriefSaveFailed" } }),
          ]));
        }
        if (navigation === "other") {
          expect(runtime.projection.getSnapshot().selectedSessionId).toBe("session-other");
          expect(runtime.projection.getSnapshot().taskBrief.objective).toBe("Goal for session-other");
          expect(await bounded(runtime.actions.selectSession("session-fixture"))).toBe(true);
        }
        expect(runtime.projection.getSnapshot().taskBrief.objective).toBe(
          settlement === "success" ? "Edited original-session goal"
            : settlement === "not-applied" ? "Competing original-session goal" : "Goal for session-fixture");
        expect(transport.requests.filter((method) => method === "task/brief/update")).toHaveLength(1);
      } finally {
        await releaseFixture(transport);
      }
    });
  }
}

function installTransport(
  failingMethod?: "initialize" | "session/list",
  failClose = false,
  deliveryEnabled = false,
  recoveryCursor?: 2 | 3,
): StartupTransport {
  const transport = new StartupTransport(failingMethod, failClose, deliveryEnabled, recoveryCursor);
  vi.spyOn(AppWebSocketTransport, "connect").mockImplementation(async ({ onState }) => {
    onState?.({ status: "ready", epoch: "E".repeat(22), sequence: recoveryCursor ?? 0 });
    return transport as unknown as AppWebSocketTransport;
  });
  return transport;
}

class StartupTransport implements AppByteTransport {
  readonly readable = this.framesAsBytes();
  readonly readerExited = deferred<void>();
  readonly requests: string[] = [];
  readonly results = new Map<string, unknown>();
  readonly heldRequest = deferred<WireRequest>();
  taskBriefOwnership = false;
  private readonly briefs = new Map<string, TaskBriefReadResult>();
  private pendingSettlement: WireRequest | undefined;
  closeCalls = 0;
  closed = false;
  private readonly frames: Uint8Array[] = [];
  private wake: (() => void) | undefined;

  rejectRequest(id: string): void { this.sendRemoteError(id); }

  constructor(
    private readonly failingMethod: "initialize" | "session/list" | undefined,
    private readonly failClose: boolean,
    private readonly deliveryEnabled: boolean,
    private readonly recoveryCursor?: 2 | 3,
  ) {
    if (recoveryCursor === 2) {
      // A legal same-epoch replay carries the old process notification before
      // any response to this renderer; it is not a second initialization.
      this.send({ jsonrpc: "2.0", method: "run/event", params: {
        schemaVersion: 1, eventId: "initialized-fixture", sessionId: "", runId: "",
        turnId: "", toolCallId: "", sequence: 1, occurredAt: "2026-10-28T00:00:00Z",
        type: "initialized", authoritative: true, data: {},
      } });
    }
  }

  async write(bytes: Uint8Array): Promise<void> {
    if (this.closed) throw new Error("Fixture transport is closed");
    const request = JSON.parse(new TextDecoder().decode(bytes)) as WireRequest;
    this.requests.push(request.method);
    if (this.results.has(request.method)) {
      this.send({ jsonrpc: "2.0", id: request.id, result: this.results.get(request.method) });
      return;
    }
    if (this.recoveryCursor !== undefined) {
      if (request.method === "runtime/attach") {
        this.send({ jsonrpc: "2.0", id: request.id, result: initializationResult(this.deliveryEnabled) });
        return;
      }
      if (request.method === "runtime/list") {
        this.send({ jsonrpc: "2.0", id: request.id, result: { runs: [] } });
        return;
      }
      if (request.method === "initialize") {
        this.send({ jsonrpc: "2.0", id: request.id, error: {
          code: -32002, message: "Original Host is already initialized",
          data: { reasonCode: "protocol.invalid-state" },
        } });
        return;
      }
    }
    if (request.method === "runtime/attach") {
      this.send({ jsonrpc: "2.0", id: request.id, error: {
        code: -32001, message: "Fresh fixture Host is not initialized",
        data: { reasonCode: "protocol.not-initialized" },
      } });
      return;
    }
    if (request.method === this.failingMethod) {
      this.send({
        jsonrpc: "2.0",
        id: request.id,
        error: {
          code: -32603,
          message: "retained startup failure",
          data: { reasonCode: "protocol.internal-error" },
        },
      });
      return;
    }
    if (request.method === "initialize") {
      this.send({ jsonrpc: "2.0", id: request.id, result: initializationResult(this.deliveryEnabled) });
      this.send({
        jsonrpc: "2.0",
        method: "run/event",
        params: {
          schemaVersion: 1, eventId: "initialized-fixture", sessionId: "", runId: "",
          turnId: "", toolCallId: "", sequence: 1, occurredAt: "2026-10-28T00:00:00Z",
          type: "initialized", authoritative: true, data: {},
        },
      });
      return;
    }
    if (request.method === "session/list") {
      this.send({
        jsonrpc: "2.0", id: request.id,
        result: { sessions: this.deliveryEnabled ? [session(), ...(this.taskBriefOwnership
          ? [{ ...session(), sessionId: "session-other", title: "Other goal" }] : [])] : [],
          nextCursor: "", totalSessions: this.deliveryEnabled ? this.taskBriefOwnership ? 2 : 1 : 0 },
      });
      return;
    }
    if (request.method === "session/open") {
      const sessionId = String(request.params.sessionId);
      const opened = openedSession(sessionId);
      if (this.taskBriefOwnership) {
        const brief = this.briefs.get(sessionId) ?? {
          ...opened.brief, revision: 1, objective: `Goal for ${sessionId}`, updatedAt: "2026-10-28T00:00:00Z",
        };
        this.briefs.set(sessionId, brief);
        this.send({ jsonrpc: "2.0", id: request.id, result: { ...opened, brief,
          criterionEvidence: { ...opened.criterionEvidence, briefRevision: brief.revision } } });
      } else this.send({ jsonrpc: "2.0", id: request.id, result: opened });
      return;
    }
    if (this.taskBriefOwnership && request.method === "task/brief/update") {
      if (this.pendingSettlement !== undefined) throw new Error("Duplicate unsettled fixture mutation");
      this.pendingSettlement = request;
      this.heldRequest.resolve(request);
      return;
    }
    const runId = String(request.params.runId);
    if (request.method === "delivery/git/preview") {
      this.send({ jsonrpc: "2.0", id: request.id, result: commitPreview(runId) });
      return;
    }
    if (request.method === "delivery/git/push/preview") {
      this.send({ jsonrpc: "2.0", id: request.id, result: pushPreview(runId) });
      return;
    }
    if (request.method === "delivery/git/pull-request/preview") {
      this.send({ jsonrpc: "2.0", id: request.id, result: pullRequestPreview(runId) });
      return;
    }
    if (["delivery/git/push", "delivery/git/push/reconcile",
      "delivery/git/pull-request/create", "delivery/git/pull-request/reconcile"].includes(request.method)) {
      if (this.pendingSettlement !== undefined) throw new Error("Duplicate unsettled fixture mutation");
      this.pendingSettlement = request;
      this.heldRequest.resolve(request);
      return;
    }
    throw new Error("Unexpected fixture method: " + request.method);
  }

  settleHeld(settlement: "success" | "internal-error" | "not-applied"): void {
    const request = this.pendingSettlement;
    if (request === undefined) throw new Error("No fixture settlement is pending");
    this.pendingSettlement = undefined;
    if (settlement === "internal-error") {
      this.sendRemoteError(request.id);
      return;
    }
    if (request.method === "task/brief/update") {
      const sessionId = String(request.params.sessionId);
      const brief: TaskBriefReadResult = {
        sessionId, revision: 2,
        objective: settlement === "success" ? String(request.params.objective) : "Competing original-session goal",
        successCriteria: [], constraints: [], updatedAt: "2026-10-28T00:00:01Z",
      };
      this.briefs.set(sessionId, brief);
      this.send({ jsonrpc: "2.0", id: request.id, result: { applied: settlement === "success", brief } });
      return;
    }
    const params = request.params;
    const result = request.method.includes("/push")
      ? pushResult(params as unknown as GitPushParams, settlement === "success")
      : pullRequestResult(params as unknown as GitPullRequestParams, settlement === "success");
    this.send({ jsonrpc: "2.0", id: request.id, result });
  }

  private sendRemoteError(id: string): void {
    this.send({
      jsonrpc: "2.0", id,
      error: {
        code: -32603, message: "retained startup failure",
        data: { reasonCode: "protocol.internal-error" },
      },
    });
  }

  async close(): Promise<TransportExit> {
    // Match AppWebSocketTransport's idempotent physical shutdown.
    if (this.closed) return { code: 0, signal: null };
    this.closeCalls++;
    this.closed = true;
    this.signal();
    if (this.failClose) throw new Error("secondary cleanup failure");
    return { code: 0, signal: null };
  }

  private send(frame: unknown): void {
    // jsdom supplies Node TextEncoder bytes; the transport contract uses this realm's Uint8Array.
    const encoded = new TextEncoder().encode(JSON.stringify(frame) + "\n");
    this.frames.push(Uint8Array.from(encoded));
    this.signal();
  }

  private signal(): void {
    const wake = this.wake;
    this.wake = undefined;
    wake?.();
  }

  private async *framesAsBytes(): AsyncGenerator<Uint8Array> {
    try {
      while (true) {
        const frame = this.frames.shift();
        if (frame !== undefined) yield frame;
        else if (this.closed) return;
        else await new Promise<void>((resolve) => { this.wake = resolve; });
      }
    } finally {
      this.readerExited.resolve();
    }
  }
}

function initializationResult(deliveryEnabled: boolean): InitializeResult {
  return {
    protocolVersion: "2", runtimeVersion: "startup-fixture", lifecycle: "multi-task-process",
    retainedRunIds: [], negotiated: { ...DEFAULT_CLIENT_CAPABILITIES },
    capabilities: {
      ...DEFAULT_CLIENT_CAPABILITIES,
      planRuns: false, projectCatalog: false, sessionList: true,
      sessionRename: false, sessionArchive: false, sessionDelete: false,
      sessionLineage: false, sessionFork: false, sessionModelProfileFork: false,
      sessionHistoricalFork: false, sessionRecovery: false, deliveryRecovery: false,
      sessionTranscript: true, sessionInputs: true, sessionRunEvidence: true,
      productState: false, taskBrief: true, gitDelivery: deliveryEnabled,
      workspaceChangeRevert: false, productArtifacts: false, workspaceReferences: false,
      workspaceFilePreview: false, agentSkills: false, providerStatus: false,
      managedWorktrees: false, interactiveTerminals: false,
      steer: false, followUp: false, parallelRuns: false,
      maxFrameBytes: 1_048_576, maxArtifactPageBytes: 65_536, maxDiffEntries: 256,
      maxProjectListEntries: 32, maxProjectSessionEntries: 12, maxSessionListEntries: 100,
      maxSessionLineageEntries: 512, maxSessionTranscriptItems: 512, maxSessionRunEvidenceItems: 128,
      maxProductArtifactBytes: 16_777_216, maxProductArtifactChunkBytes: 262_144,
      maxProductArtifactPageBytes: 65_536, maxProductArtifactContextBytes: 2_097_152,
      maxWorkspaceReferenceResults: 100, maxWorkspacePreviewBytes: 262_144,
      maxWorkspacePreviewLines: 1_000, maxGitDeliveryFiles: 256, maxSkillResults: 100,
      maxActiveSkills: 8, maxSkillContextBytes: 2_097_152, maxActiveRuns: 1,
      maxProcessRuns: 256, maxTerminalSessions: 4, maxTerminalReadCharacters: 65_536,
      maxTerminalWriteCharacters: 65_536, maxTerminalRetainedCharacters: 1_048_576,
    },
    productHost: {
      available: false, workspaceName: "", workspacePath: "", repository: false,
      repositoryRoot: "", branch: "", dirtyKnown: false, dirty: false,
      provider: "", model: "", reasoningEffort: "", defaultModelProfileId: "", modelProfiles: [],
    },
  };
}

type WireRequest = {
  readonly id: string;
  readonly method: string;
  readonly params: Readonly<Record<string, unknown>>;
};

function session(): SessionSummary {
  return {
    sessionId: "session-fixture", title: "Retained delivery", updatedAt: "2026-10-28T00:00:00Z",
    messageCount: 2, provider: "fixture", model: "fixture", reasoningEffort: "",
    maxOutputTokens: 1_024, completion: "COMPLETED", continuation: "NORMAL",
    forkedFromSessionId: "", forkedFromVersion: 0, taskOutcome: "CHANGES_READY",
    executionEnvironment: "LOCAL",
  };
}

function openedSession(sessionId = "session-fixture"): SessionOpenResult {
  return {
    sessionId,
    transcript: {
      sessionId, found: true, snapshotVersion: 1, beforeSequence: 2,
      items: [], hasMore: false, nextBeforeSequence: 0,
    },
    inputs: { sessionId, items: [] },
    brief: { sessionId, revision: 0, objective: "", successCriteria: [], constraints: [], updatedAt: "" },
    criterionEvidence: { sessionId, briefRevision: 0, runId: "", criteria: [] },
    evidence: {
      sessionId, found: true, snapshotVersion: 1, beforeVersion: 2,
      items: [], hasMore: false, nextBeforeVersion: 0,
    },
  };
}

function commitPreview(runId: string): GitDeliveryPreviewResult {
  return {
    ...localDeliveryTarget(true),
    outcome: "ALREADY_COMMITTED", sessionId: "session-fixture", runId,
    branch: "", headOid: "", treeOid: "", previewDigest: "", suggestedMessage: "",
    verificationKind: "", files: [], reasonCode: "", explanation: "",
    receipt: [{
      operationId: "d34784d8-ae63-4f85-a44a-f6f628f1ba57",
      sessionId: "session-fixture", runId, branch: "main", commitOid: "4".repeat(40),
      parentOid: "1".repeat(40), treeOid: "2".repeat(40), message: "Retained commit",
      committedAt: "2026-10-28T00:00:00Z",
    }],
  };
}

function pushPreview(runId: string): GitPushPreviewResult {
  return {
    outcome: "READY", sessionId: "session-fixture", runId,
    remote: "origin", remoteLocation: "https://example.invalid/fixture/repo.git",
    branch: "main", remoteRef: "refs/heads/main", localOid: "4".repeat(40),
    remoteOid: "1".repeat(40), previewDigest: "a".repeat(64),
    receipt: [], reasonCode: "", explanation: "",
  };
}

function pullRequestPreview(runId: string): GitPullRequestPreviewResult {
  return {
    outcome: "READY", sessionId: "session-fixture", runId,
    host: "example.invalid", repository: "fixture/repo", baseBranch: "main", headBranch: "work",
    commitOid: "4".repeat(40), previousRequestNumber: 0, suggestedTitle: "Retained title",
    suggestedBody: "Retained body", previewDigest: "b".repeat(64),
    receipt: [], reasonCode: "", explanation: "",
  };
}

function pushResult(params: GitPushParams, applied: boolean): GitPushResult {
  if (!applied) return {
    outcome: "NOT_PUSHED", operationId: params.operationId,
    sessionId: params.sessionId, runId: params.runId, currentRemoteOid: params.expectedRemoteOid,
    receipt: [], reasonCode: "delivery.push-rejected", explanation: "Remote refused the update before applying it",
  };
  return {
    outcome: "PUSHED", operationId: params.operationId,
    sessionId: params.sessionId, runId: params.runId, currentRemoteOid: params.expectedLocalOid,
    receipt: [{
      sessionId: params.sessionId, runId: params.runId,
      remote: params.remote, remoteLocation: params.remoteLocation, branch: params.branch,
      remoteRef: params.remoteRef, commitOid: params.expectedLocalOid,
      previousRemoteOid: params.expectedRemoteOid, observedAt: "2026-10-28T00:00:00Z",
    }],
    reasonCode: "", explanation: "",
  };
}

function pullRequestResult(params: GitPullRequestParams, applied: boolean): GitPullRequestResult {
  if (!applied) return {
    outcome: "NOT_CREATED", operationId: params.operationId, sessionId: params.sessionId, runId: params.runId,
    receipt: [], reasonCode: "delivery.pull-request-rejected", explanation: "Server refused to create the request",
  };
  return {
    outcome: "CREATED", operationId: params.operationId,
    sessionId: params.sessionId, runId: params.runId,
    receipt: [{
      number: 1, url: "https://example.invalid/fixture/repo/pull/1",
      host: params.host, repository: params.repository,
      baseBranch: params.baseBranch, headBranch: params.headBranch,
      commitOid: params.expectedCommitOid, title: params.title, draft: params.draft,
      state: "OPEN", observedAt: "2026-10-28T00:00:00Z",
    }],
    reasonCode: "", explanation: "",
  };
}

async function releaseFixture(transport: StartupTransport): Promise<void> {
  if (!transport.closed) await bounded(transport.close().catch(() => undefined));
  await bounded(transport.readerExited.promise);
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
        timer = setTimeout(() => reject(new Error("Startup ownership did not settle within 2 seconds")), 2_000);
      }),
    ]);
  } finally {
    if (timer !== undefined) clearTimeout(timer);
  }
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
