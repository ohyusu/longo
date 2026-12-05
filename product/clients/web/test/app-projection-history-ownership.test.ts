import { exactTextSha256, type AppEvent, type SessionRunEvidence, type SessionSummary } from "@ohyusu/longo-app-client/client";
import { parseTerminalDeliveryEvidence } from "@ohyusu/longo-app-client/delivery-evidence";
import { createEmptyProjectionSnapshot, ProjectionStore } from "@ohyusu/longo-app-client/projection";
import { expect, test } from "vitest";
import { AppProjectionController } from "@/projection/app-projection-controller";

const SESSION = "session-current";
const CURRENT_RUN = "run-current";
const HISTORICAL_RUN = "run-historical";
const DRAFT = "The current answer is still being verified.";

test.each(["COMPLETED", "FAILED", "UNKNOWN"] as const)(
  "settling the exact Run as %s invalidates its unpublished assistant frame",
  (status) => {
    const scheduled: Array<() => void> = [];
    const { controller, store, emit } = activeProjection((commit) => scheduled.push(commit));
    emit("assistant/delta", { text: "Unsettled provider text" });
    expect(store.getSnapshot().liveAssistant).toBeUndefined();
    expect(scheduled).toHaveLength(1);

    emit(status === "COMPLETED" ? "run/completed" : "run/failed", terminalData(status));
    scheduled.shift()?.();

    expect(store.getSnapshot().liveAssistant).toBeUndefined();
    expect(store.getSnapshot().phase).toBe(status.toLowerCase());
    expect(controller.activeRunId()).toBe("");
    expect(store.getSnapshot().committedRows).not.toContainEqual(
      expect.objectContaining({ kind: "assistant", markdown: "Unsettled provider text" }),
    );
  },
);

test("an empty canonical final clears unpublished text before the failed Run frame arrives", () => {
  const scheduled: Array<() => void> = [];
  const { store, emit } = activeProjection((commit) => scheduled.push(commit));
  emit("assistant/delta", { text: "Provider output before failure" });

  // RunEventProjector emits this final even when the failed response has no
  // accepted text; MODEL_RESPONSE_OBSERVED/assistant/end need not precede it.
  emit("assistant/final", { characters: 0, chunks: 0, sha256: exactTextSha256("") });
  scheduled.shift()?.();

  expect(store.getSnapshot().liveAssistant).toBeUndefined();
  expect(store.getSnapshot().phase).toBe("running");
  emit("run/failed", terminalData("FAILED"));
  expect(store.getSnapshot().phase).toBe("failed");
  expect(store.getSnapshot().liveAssistant).toBeUndefined();
});

test.each([
  ["COMPLETED", true], ["FAILED", true],
  ["COMPLETED", false], ["FAILED", false],
] as const)(
  "historical %s settlement preserves the current pending frame (old frame painted: %s)",
  (status, oldFramePainted) => {
    const scheduled: Array<() => void> = [];
    const store = new ProjectionStore(createEmptyProjectionSnapshot(), {
      scheduleVolatileCommit: (commit) => scheduled.push(commit),
    });
    const controller = new AppProjectionController(store);
    controller.sessions([session()]);
    controller.selectSession(SESSION);
    controller.accept(occurrenceEvent(HISTORICAL_RUN, "run/started", { messageId: "old-input" }, ""));
    controller.accept(occurrenceEvent(HISTORICAL_RUN, "assistant/delta", { text: "Old displayed text" }, ""));
    if (oldFramePainted) scheduled.shift()?.();
    expect(store.getSnapshot().liveAssistant?.runId).toBe(oldFramePainted ? HISTORICAL_RUN : undefined);

    controller.accept(occurrenceEvent(CURRENT_RUN, "run/started", { messageId: "new-input" }, ""));
    controller.accept(occurrenceEvent(CURRENT_RUN, "assistant/delta", { text: "New pending text" }, ""));
    expect(store.getSnapshot().liveAssistant?.runId).toBe(oldFramePainted ? HISTORICAL_RUN : undefined);
    expect(scheduled).toHaveLength(oldFramePainted ? 1 : 2);

    controller.sessionRunEvidence(SESSION, [historical(status)], false, true);
    expect(store.getSnapshot().liveAssistant).toBeUndefined();
    expect(store.getSnapshot().phase).toBe("running");
    expect(controller.activeRunId()).toBe(CURRENT_RUN);
    if (!oldFramePainted) {
      scheduled.shift()?.();
      expect(store.getSnapshot().liveAssistant).toBeUndefined();
    }
    scheduled.shift()?.();

    expect(store.getSnapshot().liveAssistant).toMatchObject({
      runId: CURRENT_RUN, markdown: "New pending text", streaming: true,
    });
    expectHistoricalRow(store.getSnapshot().committedRows, status);
  },
);

test("a cleared Run's delayed callback cannot consume the next Run's pending frame", () => {
  const scheduled: Array<() => void> = [];
  const { controller, store, emit } = activeProjection((commit) => scheduled.push(commit));
  emit("assistant/delta", { text: "Old pending text" });
  emit("run/failed", terminalData("FAILED"));
  controller.accept(occurrenceEvent("run-next", "run/started", { messageId: "next-input" }, ""));
  controller.accept(occurrenceEvent("run-next", "assistant/delta", { text: "Next Run text" }, ""));
  expect(scheduled).toHaveLength(2);

  scheduled.shift()?.();
  expect(store.getSnapshot().liveAssistant).toBeUndefined();
  scheduled.shift()?.();
  expect(store.getSnapshot().liveAssistant).toMatchObject({
    runId: "run-next", markdown: "Next Run text",
  });
});

test("a normal assistant end commits the pending text once and invalidates its delayed frame", () => {
  const scheduled: Array<() => void> = [];
  const { store, emit } = activeProjection((commit) => scheduled.push(commit));
  emit("assistant/delta", { text: "Complete provider response" });
  emit("assistant/end", {});
  scheduled.shift()?.();

  expect(store.getSnapshot().liveAssistant).toBeUndefined();
  expect(store.getSnapshot().committedRows.filter((row) => row.kind === "assistant")).toEqual([
    expect.objectContaining({ markdown: "Complete provider response", streaming: false }),
  ]);
});


for (const status of ["COMPLETED", "FAILED"] as const) {
  test(`historical ${status} evidence preserves the current live assistant`, () => {
    const { controller, store, emit } = activeProjection();
    emit("assistant/delta", { text: "Current streamed text" });
    const before = store.getSnapshot();

    controller.sessionRunEvidence(SESSION, [historical(status)], false, true);

    const after = store.getSnapshot();
    expect(after.liveAssistant).toBe(before.liveAssistant);
    expect(after.phase).toBe("running");
    expect(controller.activeRunId()).toBe(CURRENT_RUN);
    expectHistoricalRow(after.committedRows, status);
    emit("assistant/delta", { text: " continues." });
    expect(store.getSnapshot().liveAssistant?.markdown).toBe("Current streamed text continues.");
  });
}

test("historical evidence preserves the current finalization phase", () => {
  const { controller, store, emit } = activeProjection();
  retractCurrentDraft(emit);
  controller.sessionRunEvidence(SESSION, [historical("FAILED")], false, true);

  emit("assistant/start", { modelId: "fixture-model" }, "turn-finalization");

  expect(store.getSnapshot().modelActivity).toMatchObject({
    runId: CURRENT_RUN, phase: "finalizing",
  });
  expect(controller.activeRunId()).toBe(CURRENT_RUN);
  expectHistoricalRow(store.getSnapshot().committedRows, "FAILED");
});

test("historical evidence preserves the current retracted draft for UNKNOWN settlement", () => {
  const { controller, store, emit } = activeProjection();
  retractCurrentDraft(emit);
  controller.sessionRunEvidence(SESSION, [historical("FAILED")], false, true);

  emit("run/failed", terminalData("UNKNOWN"));

  expect(store.getSnapshot().committedRows).toEqual(expect.arrayContaining([
    expect.objectContaining({
      id: `assistant:unverified-draft:${CURRENT_RUN}`,
      runId: CURRENT_RUN, kind: "assistant", phase: "commentary", markdown: DRAFT,
    }),
    expect.objectContaining({ id: `unknown:${CURRENT_RUN}`, runId: CURRENT_RUN, kind: "unknown" }),
  ]));
  expectHistoricalRow(store.getSnapshot().committedRows, "FAILED");
  expect(store.getSnapshot().phase).toBe("unknown");
  expect(controller.activeRunId()).toBe("");
});

for (const status of ["COMPLETED", "FAILED"] as const) {
  test(`the current run's own ${status} settlement still clears its live assistant`, () => {
    const { controller, store, emit } = activeProjection();
    emit("assistant/delta", { text: "Current incomplete presentation" });
    expect(store.getSnapshot().liveAssistant?.runId).toBe(CURRENT_RUN);

    emit(status === "COMPLETED" ? "run/completed" : "run/failed", terminalData(status));

    expect(store.getSnapshot().liveAssistant).toBeUndefined();
    expect(store.getSnapshot().phase).toBe(status === "COMPLETED" ? "completed" : "failed");
    expect(controller.activeRunId()).toBe("");
  });
}

test("cold historical hydration still adopts terminal review evidence", () => {
  const store = new ProjectionStore(createEmptyProjectionSnapshot());
  const controller = new AppProjectionController(store);
  controller.sessions([session()]);
  controller.selectSession(SESSION);

  controller.sessionRunEvidence(SESSION, [historical("COMPLETED")], false);

  expect(store.getSnapshot()).toMatchObject({
    phase: "completed",
    usage: { runId: HISTORICAL_RUN, inputTokens: "17", outputTokens: "3" },
    verification: { status: "passed", relation: "CURRENT" },
  });
  expectHistoricalRow(store.getSnapshot().committedRows, "COMPLETED");
  expect(controller.activeRunId()).toBe("");
});

test("historical evidence for a different Session leaves the active projection untouched", () => {
  const { controller, store, emit } = activeProjection();
  emit("assistant/delta", { text: "Exact current text" });
  const before = store.getSnapshot();

  controller.sessionRunEvidence("session-other", [historical("FAILED")], false, true);

  expect(store.getSnapshot()).toBe(before);
  expect(controller.activeRunId()).toBe(CURRENT_RUN);
});

type Emit = (type: string, data: AppEvent["data"], turnId?: string) => void;

function activeProjection(
  scheduleVolatileCommit: (commit: () => void) => void = (commit) => commit(),
): {
  readonly controller: AppProjectionController;
  readonly store: ProjectionStore;
  readonly emit: Emit;
} {
  const store = new ProjectionStore(createEmptyProjectionSnapshot(), { scheduleVolatileCommit });
  const controller = new AppProjectionController(store);
  let sequence = 0;
  const emit: Emit = (type, data, turnId = "turn-current") => {
    const terminal = type === "run/completed" || type === "run/failed";
    const event: AppEvent = {
      schemaVersion: 1, eventId: `current-event-${++sequence}`,
      sessionId: SESSION, runId: CURRENT_RUN, turnId: terminal ? "" : turnId, toolCallId: "",
      sequence, occurredAt: "2026-10-28T12:00:00Z", type, authoritative: true, data,
    };
    const delivery = terminal ? parseTerminalDeliveryEvidence(event) : undefined;
    if (terminal) expect(delivery).toBeDefined();
    controller.accept(event, delivery);
  };
  controller.sessions([session()]);
  controller.queueUserPrompt("Continue the current task.");
  emit("run/started", { state: "RUNNING", messageId: "input-current" }, "");
  emit("assistant/start", { modelId: "fixture-model" });
  return { controller, store, emit };
}

function retractCurrentDraft(emit: Emit): void {
  emit("assistant/delta", { text: DRAFT });
  emit("assistant/end", {});
  emit("assistant/retracted", { reasonCode: "code.verification-before-final" });
}

function historical(status: "COMPLETED" | "FAILED"): SessionRunEvidence {
  const data = terminalData(status);
  const event: AppEvent = {
    schemaVersion: 1, eventId: "historical-terminal", sessionId: SESSION,
    runId: HISTORICAL_RUN, turnId: "", toolCallId: "", sequence: 1,
    occurredAt: "2026-10-28T11:00:00Z",
    type: status === "COMPLETED" ? "run/completed" : "run/failed",
    authoritative: true, data,
  };
  expect(parseTerminalDeliveryEvidence(event)).toBeDefined();
  return {
    sessionVersion: 2, runId: HISTORICAL_RUN, occurredAt: event.occurredAt,
    terminalType: status, data,
  };
}

function expectHistoricalRow(
  rows: ReturnType<ProjectionStore["getSnapshot"]>["committedRows"],
  status: "COMPLETED" | "FAILED",
): void {
  expect(rows).toContainEqual(expect.objectContaining({
    id: status === "COMPLETED" ? `changes:${HISTORICAL_RUN}` : `run-failed:${HISTORICAL_RUN}`,
    runId: HISTORICAL_RUN, kind: status === "COMPLETED" ? "change" : "notice",
  }));
}

function terminalData(status: "COMPLETED" | "FAILED" | "UNKNOWN"): AppEvent["data"] {
  const complete = status === "COMPLETED";
  return {
    status,
    reasonCode: complete ? "code.completed" : status === "UNKNOWN"
      ? "code.operation-outcome-unknown" : "code.runtime-incomplete",
    explanation: complete ? "Retained changes and checks completed." : "The exact run did not complete.",
    runtimeTermination: status === "UNKNOWN" ? "MODEL_OUTCOME_UNKNOWN" : status,
    eventProjectionComplete: true,
    changeCount: complete ? 1 : 0, changeEvidenceTruncated: false,
    verification: {
      required: complete, relation: complete ? "CURRENT" : "NONE", kind: complete ? "MAVEN" : "NONE",
      commandDigest: complete ? "a".repeat(64) : "",
      workspaceDigest: complete ? "b".repeat(64) : "",
      currentWorkspaceDigest: "b".repeat(64),
      scopeComplete: complete, evidenceComplete: complete, admitted: complete, attempts: [],
    },
    execution: { workspaceAuthority: "WORKSPACE_WRITE", commandOccurrences: [], complete: true },
    usage: {
      inputTokens: "17", outputTokens: "3", cost: "0",
      inputTokensReported: true, outputTokensReported: true, costReported: false, complete: false,
    },
    artifacts: [], approvalReceipts: [],
  };
}

function session(): SessionSummary {
  return {
    sessionId: SESSION, title: "Current task with retained history", updatedAt: "2026-10-28T11:00:00Z",
    messageCount: 2, provider: "fixture", model: "fixture-model", reasoningEffort: "",
    maxOutputTokens: 1_024, completion: "COMPLETED", continuation: "NORMAL",
    forkedFromSessionId: "", forkedFromVersion: 0, taskOutcome: "CHANGES_READY", executionEnvironment: "LOCAL",
  };
}

const REUSED_CALL = "provider-call-reused";

test("keeps separate historical tool rows when another Run reuses a provider call ID", () => {
  const store = new ProjectionStore(createEmptyProjectionSnapshot());
  const controller = new AppProjectionController(store);
  controller.sessions([session()]);
  for (const runId of [HISTORICAL_RUN, CURRENT_RUN]) {
    controller.queueUserPrompt(runId);
    controller.accept(occurrenceEvent(runId, "run/started", { messageId: "input-" + runId }, ""));
    controller.accept(occurrenceEvent(runId, "tool/started", { toolName: "run_command" }));
    controller.accept(occurrenceEvent(runId, "tool/finished", { toolName: "run_command", outcome: "SUCCEEDED" }));
    const terminal = occurrenceEvent(runId, "run/completed", terminalData("COMPLETED"), "");
    controller.accept(terminal, parseTerminalDeliveryEvidence(terminal));
  }

  const rows = store.getSnapshot().committedRows.filter((row) => row.kind === "work-group");
  expect(rows.map((row) => row.runId)).toEqual([HISTORICAL_RUN, CURRENT_RUN]);
  expect(new Set(rows.map((row) => row.id)).size).toBe(2);
});

test("limits UNKNOWN tool settlement to the original Run occurrence", () => {
  const store = new ProjectionStore(createEmptyProjectionSnapshot());
  const controller = new AppProjectionController(store);
  const historicalRow = retainedToolRow(HISTORICAL_RUN);
  const currentRow = retainedToolRow(CURRENT_RUN);
  store.applyAuthoritative((current) => ({ ...current, committedRows: [historicalRow, currentRow] }));

  controller.accept(occurrenceEvent(CURRENT_RUN, "operation/unknown", {
    errorCode: "tool.outcome-unknown", reasonCode: "operation.outcome-unknown",
  }));

  const rows = store.getSnapshot().committedRows;
  expect(rows.find((row) => row.runId === HISTORICAL_RUN)).toBe(historicalRow);
  expect(rows.find((row) => row.id === currentRow.id)).toMatchObject({
    operations: [{ status: "unknown" }],
  });
});

test("binds terminal output only to the original Run occurrence", () => {
  const store = new ProjectionStore(createEmptyProjectionSnapshot());
  const controller = new AppProjectionController(store);
  const historicalRow = retainedToolRow(HISTORICAL_RUN);
  const currentRow = retainedToolRow(CURRENT_RUN);
  store.applyAuthoritative((current) => ({ ...current, committedRows: [historicalRow, currentRow] }));
  const terminal = occurrenceEvent(CURRENT_RUN, "run/completed", {
    ...terminalData("COMPLETED"),
    artifacts: [{
      uri: "artifact://" + "c".repeat(32), stream: "stdout", toolCallId: REUSED_CALL,
      digest: "d".repeat(64), sizeBytes: 128, truncated: false,
    }],
  }, "");
  const delivery = parseTerminalDeliveryEvidence(terminal);
  expect(delivery).toBeDefined();

  controller.accept(terminal, delivery);

  const rows = store.getSnapshot().committedRows;
  expect(rows.find((row) => row.runId === HISTORICAL_RUN)).toBe(historicalRow);
  expect(rows.find((row) => row.id === currentRow.id)).toMatchObject({
    operations: [{ artifactRefs: [{ uri: "artifact://" + "c".repeat(32) }] }],
  });
});

function occurrenceEvent(
  runId: string, type: string, data: AppEvent["data"], toolCallId = REUSED_CALL,
): AppEvent {
  return {
    schemaVersion: 1, eventId: runId + ":" + type, sessionId: SESSION, runId,
    turnId: "turn-" + runId, toolCallId, sequence: 1,
    occurredAt: "2026-11-16T12:00:00Z", type, authoritative: true, data,
  };
}

function retainedToolRow(runId: string): Extract<
  ReturnType<ProjectionStore["getSnapshot"]>["committedRows"][number],
  { kind: "work-group" }
> {
  return {
    id: "retained-tool:" + runId, kind: "work-group", sessionId: SESSION, runId,
    occurredAt: "2026-11-16T11:00:00Z", label: "run_command", status: "complete",
    operations: [{
      id: REUSED_CALL, kind: "other", label: "run_command", primaryPath: "echo",
      summary: "", status: "success", smallFacts: [], artifactRefs: [],
    }],
  };
}


test.each([HISTORICAL_RUN, "run-repair"])("restores approval from its original declaration when the tool result is committed by %s", (toolCommitRun) => {
  const store = new ProjectionStore(createEmptyProjectionSnapshot());
  const controller = new AppProjectionController(store);
  controller.sessions([session()]);
  controller.selectSession(SESSION);
  controller.sessionTranscript(SESSION, [
    ...retainedToolTranscript(HISTORICAL_RUN, "SUCCEEDED", 1).map((item) =>
      item.role === "TOOL" ? { ...item, runId: toolCommitRun } : item,
    ),
    ...retainedToolTranscript(CURRENT_RUN, "FAILED", 3),
  ], false);
  const original = historical("COMPLETED");
  controller.sessionRunEvidence(SESSION, [{
    ...original,
    data: {
      ...original.data,
      approvalReceipts: [{
        sessionId: SESSION, runId: HISTORICAL_RUN, turnId: "turn-" + HISTORICAL_RUN,
        toolCallId: REUSED_CALL, approvalId: "approval-original", toolName: "run_command",
        argumentsSha256: "c".repeat(64), effectKind: "WRITE", policy: "product.exact-effect-approval",
        requestExpiresAt: "2026-10-28T11:02:00Z", outcome: "APPROVED", actor: "local-user",
        reason: "Original exact command approved", decidedAt: "2026-10-28T11:00:15Z",
        scope: "ONCE", automatic: false, grantScopeId: "", grantKind: "",
      }],
    },
  }], false);

  expect(store.getSnapshot().committedRows.find((row) => row.kind === "approval")).toMatchObject({
    runId: HISTORICAL_RUN, toolCallId: REUSED_CALL, executionStatus: "succeeded",
  });
});

function retainedToolTranscript(
  runId: string, toolOutcome: "SUCCEEDED" | "FAILED", sequence: number,
): Parameters<AppProjectionController["sessionTranscript"]>[1] {
  const common = {
    runId, content: "", contentTruncated: false, unsafeCharactersReplaced: false,
    promptReferences: [], promptAttachments: [], structuredInputTruncated: false,
    toolCallsTruncated: false, createdAt: "2026-10-28T10:59:00Z",
  };
  return [{
    ...common, sequence, messageId: runId + "-assistant", role: "ASSISTANT",
    toolCalls: [{ toolCallId: REUSED_CALL, toolName: "run_command",
      argumentsJson: '{"argv":["echo","ok"]}', argumentsTruncated: false }],
    inResponseTo: "", toolName: "", toolOutcome: "", toolErrorCode: "",
  }, {
    ...common, sequence: sequence + 1, messageId: runId + "-tool", role: "TOOL",
    toolCalls: [], inResponseTo: REUSED_CALL, toolName: "run_command",
    toolOutcome, toolErrorCode: toolOutcome === "FAILED" ? "fixture.failed" : "",
  }];
}
