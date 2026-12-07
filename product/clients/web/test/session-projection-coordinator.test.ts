import {
  Sha256Accumulator,
  type AppEvent,
  type SessionSummary,
} from "@ohyusu/longo-app-client/client";
import { ProjectionStore, type ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";
import { SessionProjectionCoordinator } from "@/projection/session-projection-coordinator";
import { describe, expect, test, vi } from "vitest";

describe("SessionProjectionCoordinator", () => {
  test("keeps retry timing with its task across navigation and only advances on Host events", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());
    coordinator.accept(event("run/started", "session-current", "run-current", { messageId: "message-current" }));
    coordinator.accept(event("assistant/start", "session-current", "run-current", {}));
    const retry = {
      providerCode: "product.provider-retry-v1", phase: "BACKOFF", failureCode: "DEEPSEEK_HTTP_429",
      failedAttempt: "1", nextAttempt: "2", maxAttempts: "3", delayMillis: "120000",
    };
    coordinator.accept({ ...event("provider/retry", "session-current", "run-current", retry),
      occurredAt: "2026-08-23T10:00:01Z" });
    const waiting = view.getSnapshot().modelActivity;
    expect(waiting).toMatchObject({ retryPhase: "backoff", retryDelayMillis: 120_000,
      lastProgressAt: "2026-08-23T10:00:01Z" });

    coordinator.selectSession("session-previous");
    expect(view.getSnapshot().modelActivity).toBeUndefined();
    coordinator.selectSession("session-current");
    expect(view.getSnapshot().modelActivity).toEqual(waiting);
    coordinator.newTask();
    expect(view.getSnapshot().modelActivity).toBeUndefined();
    coordinator.selectSession("session-current");
    expect(view.getSnapshot().modelActivity).toEqual(waiting);
    coordinator.newTask();
    coordinator.accept({ ...event("provider/retry", "session-current", "run-current",
      { ...retry, phase: "ATTEMPT", delayMillis: "0" }), occurredAt: "2026-08-23T10:02:01Z" });
    expect(view.getSnapshot().modelActivity).toBeUndefined();
    coordinator.selectSession("session-current");
    expect(view.getSnapshot().modelActivity).toMatchObject({ retryPhase: "attempt",
      lastProgressAt: "2026-08-23T10:02:01Z" });
    expect(view.getSnapshot().modelActivity?.retryDelayMillis).toBeUndefined();
  });

  test("a delayed background start never takes over an unrelated new-task draft", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());
    coordinator.newTask();
    coordinator.selected.queueUserPrompt("This belongs to the new draft");

    coordinator.accept(event("run/started", "session-delayed", "run-delayed", {
      messageId: "message-delayed",
    }));

    expect(view.getSnapshot().selectedSessionId).toBe("");
    expect(view.getSnapshot().phase).toBe("idle");
    expect(coordinator.activeRunIdForSession("session-delayed")).toBe("run-delayed");
    expect(coordinator.snapshotForSession("session-delayed")?.committedRows)
      .not.toContainEqual(expect.objectContaining({ text: "This belongs to the new draft" }));
  });

  test("routes two concurrent Runs to independent Session projections", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const volatileCommits: Array<() => void> = [];
    const coordinator = new SessionProjectionCoordinator(
      view,
      vi.fn(),
      (commit) => volatileCommits.push(commit),
    );

    coordinator.accept(event("run/started", "session-current", "run-current", {
      messageId: "message-current",
    }));
    coordinator.newTask();
    const admission = coordinator.retainAdmission("session-second", true);
    coordinator.accept(event("run/started", "session-second", "run-second", {
      messageId: "message-second",
    }));
    admission.release();

    expect(view.getSnapshot().selectedSessionId).toBe("session-second");
    expect(coordinator.activeRunIdForSession("session-current")).toBe("run-current");
    expect(coordinator.activeRunIdForSession("session-second")).toBe("run-second");
    expect(coordinator.hasActiveRuns()).toBe(true);

    coordinator.selectSession("session-current");
    coordinator.accept(event("assistant/delta", "session-second", "run-second", {
      text: "second task keeps streaming",
    }));
    volatileCommits.shift()?.();

    expect(view.getSnapshot().selectedSessionId).toBe("session-current");
    expect(view.getSnapshot().liveAssistant).toBeUndefined();
    expect(coordinator.snapshotForSession("session-second")?.liveAssistant?.markdown)
      .toBe("second task keeps streaming");

    coordinator.accept(event("assistant/delta", "session-current", "run-current", {
      text: "current task also streams",
    }));
    volatileCommits.shift()?.();
    expect(view.getSnapshot().liveAssistant?.markdown).toBe("current task also streams");
  });

  test("background text cannot republish an old task title while a later task phase still reaches the directory", () => {
    const view = new ProjectionStore(completedSeed());
    const commits: Array<() => void> = [];
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commits.push(commit));
    coordinator.accept(event("run/started", "session-current", "run-current", { messageId: "msg-start" }));
    coordinator.selectSession("session-previous");
    coordinator.selected.sessionRenamed("session-current", "Renamed from the directory");
    const original = view.getSnapshot();
    const notified = vi.fn();
    view.subscribe(notified);

    for (let index = 0; index < 240; index++) {
      coordinator.accept(event("assistant/delta", "session-current", "run-current", { text: "x" }));
    }
    expect(commits).toHaveLength(1);
    commits[0]!();
    expect(coordinator.snapshotForSession("session-current")?.liveAssistant?.markdown).toBe("x".repeat(240));
    expect(view.getSnapshot().sessions.find((session) => session.id === "session-current")?.title)
      .toBe("Renamed from the directory");
    expect(view.getSnapshot()).toBe(original);
    expect(notified).not.toHaveBeenCalled();

    coordinator.accept({
      ...event("question/requested", "session-current", "run-current", {
        interactionId: "question-current", question: "Continue?", options: ["Continue"],
        allowFreeText: false, expiresAt: "2026-09-01T08:12:00Z",
      }),
      toolCallId: "call-question",
    });
    expect(view.getSnapshot().sessions.find((session) => session.id === "session-current")).toMatchObject({
      title: "Renamed from the directory", phase: "waiting-for-question",
    });
    expect(notified).toHaveBeenCalledOnce();

    coordinator.accept({ ...event("run/completed", "session-current", "run-current", { status: "ANSWERED" }),
      authoritative: true });
    expect(view.getSnapshot().sessions.find((session) => session.id === "session-current")).toMatchObject({
      title: "Renamed from the directory", phase: "answered",
    });
  });

  test("a background terminal event does not restore a task removed from the active directory", () => {
    const view = new ProjectionStore(completedSeed());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());
    coordinator.accept(event("run/started", "session-current", "run-current", { messageId: "msg-start" }));
    coordinator.selectSession("session-previous");
    coordinator.selected.sessions([sessionSummary("session-previous")]);
    coordinator.selected.sessions([sessionSummary("session-current")], true);
    coordinator.accept({ ...event("run/completed", "session-current", "run-current", { status: "ANSWERED" }),
      authoritative: true });
    expect(view.getSnapshot().sessions.map((session) => session.id)).not.toContain("session-current");
    expect(view.getSnapshot().archivedSessions.map((session) => session.id)).toContain("session-current");
    expect(coordinator.activeRunIdForSession("session-current")).toBe("");
  });

  test("does not remeasure inactive history for each delta of an active Run", () => {
    const view = new ProjectionStore(completedSeed());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit(), 8, 100_000);
    const markdown = vi.fn(() => "retained answer");
    coordinator.applyDisplayed((snapshot) => ({
      ...snapshot,
      committedRows: [{
        id: "retained", kind: "assistant", sessionId: "session-current", runId: "run-old",
        occurredAt: "2026-08-23T10:00:00Z", phase: "final", streaming: false,
        get markdown() { return markdown(); },
      }],
    }));
    coordinator.selectSession("session-previous");
    coordinator.accept(event("run/started", "session-previous", "run-new", { messageId: "msg-start" }));
    expect(markdown).toHaveBeenCalled();
    markdown.mockClear();
    for (let index = 0; index < 240; index++) {
      coordinator.accept(event("assistant/delta", "session-previous", "run-new", { text: "x" }));
    }
    expect(markdown).not.toHaveBeenCalled();
    expect(view.getSnapshot().liveAssistant?.markdown).toBe("x".repeat(240));

    coordinator.applySession("session-current", (current) => ({
      ...current,
      committedRows: [{ id: "large", kind: "assistant", sessionId: "session-current", runId: "run-old",
        occurredAt: "2026-08-23T10:01:00Z", phase: "final", streaming: false, markdown: "x".repeat(100_000) }],
    }));
    coordinator.accept(event("assistant/delta", "session-previous", "run-new", { text: "last" }));
    expect(coordinator.snapshotForSession("session-current")).toBeUndefined();
  });

  test("does not leak usage, queued input, or delivery state between tasks", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());
    coordinator.accept(event("run/started", "session-current", "run-current", {
      messageId: "message-current",
    }));
    coordinator.accept(event("provider/call", "session-current", "run-current", {
      call: "1",
      outcome: "SETTLED",
      terminationKind: "COMPLETED",
      failureCode: "",
      emittedEvent: "true",
      providerResponseObserved: "true",
      cancellationRequested: "false",
      normalized: "true",
      inputTokens: "100",
      cacheReadInputTokens: "75",
      cacheWriteInputTokens: "0",
      outputTokens: "20",
      reasoningOutputTokens: "10",
      inputTokensReported: "true",
      cacheReadInputTokensReported: "true",
      cacheWriteInputTokensReported: "false",
      outputTokensReported: "true",
      reasoningOutputTokensReported: "true",
      estimatedCost: "0",
      estimatedCostCurrency: "",
      estimatedCostComplete: "false",
      pricingCatalogRevision: "",
      pricingSource: "",
      contextWindowTokens: "1000000",
      contextWindowMode: "SHARED",
      promptCacheMode: "AUTOMATIC_PREFIX",
      firstEventMillis: "120",
      completionMillis: "900",
      requestShape: "INITIAL",
      requestShapeChangeReasons: "",
    }));
    coordinator.accept(event("run/input-queued", "session-current", "run-current", {
      messageId: "queued-current",
      placement: "FOLLOW_UP",
      preview: "continue the current task",
      truncated: "false",
    }));
    coordinator.applyDisplayed((current) => ({
      ...current,
      gitDelivery: { ...current.gitDelivery, phase: "previewing", operationId: "delivery-current" },
    }));

    coordinator.newTask();

    expect(view.getSnapshot()).toMatchObject({
      selectedSessionId: "",
      phase: "idle",
      usage: { providerCalls: 0, runId: "" },
      gitDelivery: { phase: "idle", operationId: "" },
    });
    expect(view.getSnapshot().pendingInputs).toEqual([]);
    expect(coordinator.snapshotForSession("session-current")).toMatchObject({
      usage: { providerCalls: 1, runId: "run-current" },
      gitDelivery: { phase: "previewing", operationId: "delivery-current" },
      pendingInputs: [expect.objectContaining({ id: "queued-current", runId: "run-current" })],
    });
  });

  test("a new-task draft can become a second live task without detaching the first", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());
    coordinator.accept(event("run/started", "session-current", "run-current", {
      messageId: "message-current",
    }));

    coordinator.newTask();
    expect(view.getSnapshot()).toMatchObject({ selectedSessionId: "", phase: "idle" });
    expect(coordinator.activeRunIdForSession("session-current")).toBe("run-current");

    const admission = coordinator.retainAdmission("session-new", true);
    coordinator.accept(event("run/started", "session-new", "run-new", {
      messageId: "message-new",
    }));
    admission.release();

    expect(view.getSnapshot()).toMatchObject({ selectedSessionId: "session-new", phase: "running" });
    expect(coordinator.activeRunIdForSession("session-current")).toBe("run-current");
    expect(coordinator.activeRunIdForSession("session-new")).toBe("run-new");
  });

  test("keeps a submitted prompt with its task across navigation and admission latency", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit(), 0);
    coordinator.newTask();
    const first = coordinator.retainAdmission("session-first", true);
    first.controller.queueUserPrompt("First task input");
    coordinator.newTask();
    const second = coordinator.retainAdmission("session-second", true);
    second.controller.queueUserPrompt("Second task input");
    expect(first.isSelected()).toBe(false);
    expect(second.isSelected()).toBe(true);

    // The RPC may acknowledge before run/started is delivered. Neither the
    // navigation cache nor another task's failure may discard this input.
    first.release();
    second.controller.clearQueuedUserPrompt();
    second.release();
    coordinator.selectSession("session-previous");
    expect(coordinator.snapshotForSession("session-first")).toBeDefined();
    coordinator.accept(event("run/started", "session-first", "run-first", {
      messageId: "message-first",
    }));

    expect(view.getSnapshot().selectedSessionId).toBe("session-previous");
    expect(coordinator.snapshotForSession("session-first")?.committedRows)
      .toContainEqual(expect.objectContaining({ kind: "user-prompt", text: "First task input" }));
    expect(coordinator.snapshotForSession("session-second")).toBeUndefined();
  });

  test("pins a recovery admission without inventing an active Run or selecting its task", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit(), 0);
    coordinator.newTask();
    const admission = coordinator.retainAdmission("session-recovering");
    coordinator.selectSession("session-previous");

    expect(admission.isSelected()).toBe(false);
    expect(coordinator.activeRunIdForSession("session-recovering")).toBe("");
    expect(coordinator.hasActiveRuns()).toBe(false);
    expect(coordinator.snapshotForSession("session-recovering")).toBeDefined();
    admission.release();
    admission.release();
    expect(coordinator.snapshotForSession("session-recovering")).toBeUndefined();
  });

  test("binds an explicit cold-start task before routing its live Run", () => {
    const seed = {
      ...createWorkbenchFixture(),
      selectedSessionId: "",
      phase: "idle" as const,
      committedRows: [],
      pendingApprovals: [],
      pendingQuestions: [],
    };
    const view = new ProjectionStore(seed);
    const coordinator = new SessionProjectionCoordinator(
      view,
      vi.fn(),
      (commit) => commit(),
    );

    coordinator.selectSession("session-current");
    coordinator.selected.queueUserPrompt("node --check kof-app.js");
    coordinator.accept(event("run/started", "session-current", "run-cold", {
      messageId: "message-cold",
    }));
    const argumentsJson = JSON.stringify({ command: "node --check kof-app.js", cwd: "." });
    const digest = new Sha256Accumulator();
    digest.update(argumentsJson);
    coordinator.accept({
      ...event("approval/requested", "session-current", "run-cold", {
        approvalId: "approval-cold",
        policy: "local-command",
        expiresAt: "2026-09-01T08:10:00Z",
        representable: true,
        call: {
          callId: "call-cold",
          toolName: "run_command",
          argumentsJson,
          argumentsSha256: digest.digestHex(),
        },
        tool: {
          name: "run_command",
          description: "Run one local command",
          effect: { kind: "LOCAL_COMMAND" },
        },
      }),
      toolCallId: "call-cold",
    });

    expect(coordinator.snapshotForSession("session-current")).toBeDefined();
    expect(coordinator.activeRunIdForSession("session-current")).toBe("run-cold");
    expect(view.getSnapshot()).toMatchObject({
      selectedSessionId: "session-current",
      phase: "waiting-for-approval",
    });
    expect(view.getSnapshot().pendingApprovals).toContainEqual(
      expect.objectContaining({
        approvalId: "approval-cold",
        toolCallId: "call-cold",
        status: "pending",
      }),
    );
    expect(view.getSnapshot().committedRows).toContainEqual(
      expect.objectContaining({
        kind: "user-prompt",
        runId: "run-cold",
        text: "node --check kof-app.js",
      }),
    );
  });

  test("reuses an empty new-task projection and releases deleted task state", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());

    coordinator.newTask();
    coordinator.newTask();
    coordinator.accept(event("run/started", "session-new", "run-new", {
      messageId: "message-new",
    }));

    coordinator.selectSession("session-previous");
    coordinator.removeSession("session-current");

    expect(coordinator.snapshotForSession("session-current")).toBeUndefined();
    expect(coordinator.snapshotForSession("session-new")).toMatchObject({
      selectedSessionId: "session-new",
      phase: "running",
    });
    expect(() => coordinator.removeSession("session-new"))
      .toThrow("Cannot remove the projection of an active task");
  });

  test("publishes background Run status into the visible task directory", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());
    coordinator.accept(event("run/started", "session-current", "run-current", {
      messageId: "message-current",
    }));
    coordinator.selectSession("session-previous");

    expect(view.getSnapshot().selectedSessionId).toBe("session-previous");
    expect(view.getSnapshot().sessions.find((session) => session.id === "session-current"))
      .toMatchObject({ phase: "running", workThreadState: "working" });
  });

  test("replaces a stale background approval summary when the task starts waiting for an answer", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());
    coordinator.accept(event("run/started", "session-current", "run-current", {
      messageId: "message-current",
    }));
    const argumentsJson = JSON.stringify({ command: "./mvnw test", cwd: "." });
    const digest = new Sha256Accumulator();
    digest.update(argumentsJson);
    coordinator.accept({
      ...event("approval/requested", "session-current", "run-current", {
        approvalId: "approval-current",
        policy: "local-command",
        expiresAt: "2026-09-01T08:10:00Z",
        representable: true,
        call: {
          callId: "call-current",
          toolName: "run_command",
          argumentsJson,
          argumentsSha256: digest.digestHex(),
        },
        tool: {
          name: "run_command",
          description: "Run one local command",
          effect: { kind: "LOCAL_COMMAND" },
        },
      }),
      toolCallId: "call-current",
    });
    coordinator.selectSession("session-previous");

    coordinator.accept({
      ...event("question/requested", "session-current", "run-current", {
        interactionId: "question-current",
        question: "Keep the current verification posture?",
        options: ["Keep it"],
        allowFreeText: false,
        expiresAt: "2026-09-01T08:12:00Z",
      }),
      toolCallId: "call-question",
    });

    expect(view.getSnapshot().selectedSessionId).toBe("session-previous");
    expect(view.getSnapshot().sessions.find((session) => session.id === "session-current"))
      .toMatchObject({ phase: "waiting-for-question", workThreadState: "needs-you" });
  });

  test("keeps task-local state when connection and catalog facts change", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());
    coordinator.accept(event("run/started", "session-current", "run-current", {
      messageId: "message-current",
    }));
    coordinator.applyDisplayed((current) => ({
      ...current,
      gitDelivery: { ...current.gitDelivery, phase: "previewing" },
    }));

    coordinator.selectSession("session-previous");
    coordinator.selected.connection({
      status: "reconnecting",
      epoch: "fixture-epoch",
      sequence: 185,
      detail: "transport resumed",
    });
    coordinator.selectSession("session-current");

    expect(view.getSnapshot().connection).toMatchObject({ status: "reconnecting", sequence: 185 });
    expect(view.getSnapshot().gitDelivery.phase).toBe("previewing");
    expect(view.getSnapshot().phase).toBe("running");
  });

  test("keeps the displayed owner stable until deletion fallback is explicit", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());

    coordinator.selected.sessions([sessionSummary("session-previous")]);

    expect(view.getSnapshot().selectedSessionId).toBe("session-current");
    coordinator.selectSession("session-previous");
    coordinator.removeSession("session-current");

    expect(view.getSnapshot().selectedSessionId).toBe("session-previous");
    expect(coordinator.snapshotForSession("session-current")).toBeUndefined();
    expect(coordinator.applySession("session-current", (current) => current)).toBe(false);
    expect(coordinator.snapshotForSession("session-current")).toBeUndefined();
  });

  test("applies a delayed Session input snapshot to its source task after navigation", () => {
    const view = new ProjectionStore(createWorkbenchFixture());
    const coordinator = new SessionProjectionCoordinator(view, vi.fn(), (commit) => commit());
    const source = coordinator.controllerForSession("session-current");

    coordinator.selectSession("session-previous");
    source.sessionInputs("session-current", [{
      inputId: "input-delayed",
      targetRunId: "run-current",
      placement: "FOLLOW_UP",
      status: "PAUSED",
      revision: 1,
      preview: "continue current task",
      previewTruncated: false,
      unsafeCharactersReplaced: false,
      createdAt: "2026-08-23T10:00:00Z",
      updatedAt: "2026-08-23T10:00:01Z",
    }]);

    expect(view.getSnapshot().pendingInputs).toEqual([]);
    expect(coordinator.snapshotForSession("session-current")?.pendingInputs)
      .toContainEqual(expect.objectContaining({ id: "input-delayed" }));
  });

  test("keeps completed task projections in a bounded least-recently-used cache", () => {
    const seed = completedSeed();
    const view = new ProjectionStore(seed);
    const coordinator = new SessionProjectionCoordinator(
      view,
      vi.fn(),
      (commit) => commit(),
      2,
    );

    coordinator.selectSession("session-a");
    coordinator.selectSession("session-b");
    coordinator.selectSession("session-c");

    expect(coordinator.snapshotForSession(seed.selectedSessionId)).toBeUndefined();
    expect(coordinator.snapshotForSession("session-a")).toBeDefined();
    expect(coordinator.snapshotForSession("session-b")).toBeDefined();
    expect(coordinator.snapshotForSession("session-c")).toBeDefined();

    coordinator.selectSession("session-d");

    expect(coordinator.snapshotForSession("session-a")).toBeUndefined();
    expect(coordinator.snapshotForSession("session-b")).toBeDefined();
    expect(coordinator.snapshotForSession("session-c")).toBeDefined();
    expect(coordinator.snapshotForSession("session-d")).toBeDefined();
  });

  test("never evicts a background task with unsettled work under cache pressure", () => {
    const view = new ProjectionStore(completedSeed());
    const coordinator = new SessionProjectionCoordinator(
      view,
      vi.fn(),
      (commit) => commit(),
      1,
    );
    coordinator.accept(event("run/started", "session-background", "run-background", {
      messageId: "message-background",
    }));

    coordinator.selectSession("session-a");
    coordinator.selectSession("session-b");
    coordinator.selectSession("session-c");

    expect(coordinator.activeRunIdForSession("session-background")).toBe("run-background");
    expect(coordinator.snapshotForSession("session-background")).toBeDefined();
    expect(coordinator.snapshotForSession("session-b")).toBeDefined();
    expect(coordinator.snapshotForSession("session-c")).toBeDefined();
    expect(coordinator.snapshotForSession("session-a")).toBeUndefined();
  });

  test("evicts a text-heavy completed projection before its count limit", () => {
    const view = new ProjectionStore(completedSeed());
    const coordinator = new SessionProjectionCoordinator(
      view,
      vi.fn(),
      (commit) => commit(),
      8,
      1_024,
    );
    coordinator.selectSession("session-heavy");
    coordinator.applyDisplayed((current) => ({
      ...current,
      committedRows: [{
        id: "heavy-answer",
        kind: "assistant",
        sessionId: "session-heavy",
        runId: "run-heavy",
        occurredAt: "2026-08-23T10:00:00Z",
        phase: "final",
        streaming: false,
        markdown: "x".repeat(2_048),
      }],
    }));

    coordinator.selectSession("session-next");

    expect(coordinator.snapshotForSession("session-heavy")).toBeUndefined();
    expect(coordinator.snapshotForSession("session-next")).toBeDefined();
  });
});

function completedSeed(): ProjectionSnapshot {
  const seed = createWorkbenchFixture();
  const { liveAssistant: _liveAssistant, ...withoutLiveAssistant } = seed;
  return {
    ...withoutLiveAssistant,
    phase: "completed" as const,
    pendingInputs: [],
    pendingApprovals: [],
    pendingQuestions: [],
    sessions: seed.sessions.map((session) => session.id === seed.selectedSessionId
      ? {
          ...session,
          phase: "completed" as const,
          taskOutcome: "answered" as const,
          workThreadState: "done" as const,
        }
      : session),
  };
}

function event(
  type: AppEvent["type"],
  sessionId: string,
  runId: string,
  data: Readonly<Record<string, unknown>>,
): AppEvent {
  return {
    schemaVersion: 1,
    eventId: `event-${type}-${sessionId}`,
    sessionId,
    runId,
    turnId: `turn-${runId}`,
    toolCallId: "",
    sequence: 1,
    occurredAt: "2026-08-23T10:00:00Z",
    type,
    authoritative: type === "run/started",
    data,
  } as AppEvent;
}

function sessionSummary(sessionId: string): SessionSummary {
  return {
    sessionId,
    title: "Persisted task",
    updatedAt: "2026-08-23T10:00:00Z",
    messageCount: 2,
    provider: "deepseek",
    model: "deepseek-v4-pro",
    reasoningEffort: "high",
    maxOutputTokens: 8_192,
    completion: "COMPLETED",
    continuation: "NORMAL",
    forkedFromSessionId: "",
    forkedFromVersion: 0,
    taskOutcome: "CHANGES_READY",
    executionEnvironment: "LOCAL",
  };
}
