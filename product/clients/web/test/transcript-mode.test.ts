import type { TimelineRow } from "@ohyusu/longo-app-client/projection";
import { describe, expect, test } from "vitest";
import { coalesceTerminalRows, groupRunProgress, transcriptIncludes } from "@/product/timeline/timeline-view";

const base = {
  sessionId: "session_1",
  runId: "run_1",
  occurredAt: "2026-08-25T08:00:00Z",
};

const exploration: TimelineRow = {
  ...base,
  id: "work_1",
  kind: "work-group",
  label: "Exploring",
  status: "complete",
  operations: [],
};

const failedCommand: TimelineRow = {
  ...base,
  id: "command_failed",
  kind: "command",
  command: "./mvnw test",
  status: "failed",
  summary: "1 failed",
  artifacts: [],
};

const passedCommand: TimelineRow = {
  ...base,
  id: "command_passed",
  kind: "command",
  command: "./mvnw test",
  status: "passed",
  summary: "18 passed",
  artifacts: [],
};

const settledChange: TimelineRow = {
  ...base,
  id: "change_applied",
  kind: "change",
  changeSetId: "changes_1",
  files: 2,
  additions: 3,
  deletions: 1,
  paths: ["src/A.ts", "src/B.ts"],
  status: "applied",
};

const commentary: TimelineRow = {
  ...base,
  id: "assistant_commentary",
  kind: "assistant",
  phase: "commentary",
  markdown: "I am checking the state transition before editing it.",
  streaming: false,
};

const finalAnswer: TimelineRow = {
  ...base,
  id: "assistant_final",
  kind: "assistant",
  phase: "final",
  markdown: "The state transition is fixed and verified.",
  streaming: false,
};

describe("transcript presentation modes", () => {
  test("normal and diagnostics preserve every authoritative row", () => {
    expect(transcriptIncludes(exploration, "NORMAL")).toBe(true);
    expect(transcriptIncludes(exploration, "DIAGNOSTICS")).toBe(true);
  });

  test("summary removes routine mechanics but preserves failures", () => {
    expect(transcriptIncludes(exploration, "SUMMARY")).toBe(false);
    expect(transcriptIncludes(passedCommand, "SUMMARY")).toBe(false);
    expect(transcriptIncludes(failedCommand, "SUMMARY")).toBe(true);
  });

  test("summary keeps the final answer but omits intermediate progress narration", () => {
    expect(transcriptIncludes(commentary, "NORMAL")).toBe(true);
    expect(transcriptIncludes(commentary, "DIAGNOSTICS")).toBe(true);
    expect(transcriptIncludes(commentary, "SUMMARY")).toBe(false);
    expect(transcriptIncludes(finalAnswer, "SUMMARY")).toBe(true);
  });

  test("ordinary views expose one terminal conclusion while diagnostics retain evidence rows", () => {
    const warning: TimelineRow = {
      ...base,
      id: "run-failed:run_1",
      kind: "notice",
      tone: "warning",
      title: "Task paused",
      detail: "Internal failure",
    };
    const verification: TimelineRow = {
      ...base,
      id: "verification",
      kind: "verification",
      label: "Checks",
      status: "passed",
      summary: "No command was required",
      artifactRefs: [],
    };
    const recovery: TimelineRow = {
      ...base,
      runId: "",
      id: "recovery",
      kind: "recovery",
      title: "Continue",
      summary: "Preserved",
      status: "available",
      prepareAvailable: true,
    };
    const rows = [warning, verification, recovery];

    expect(coalesceTerminalRows(rows, "NORMAL").map((row) => row.id)).toEqual(["run-failed:run_1"]);
    expect(coalesceTerminalRows(rows, "DIAGNOSTICS").map((row) => row.id))
      .toEqual(["run-failed:run_1", "verification", "recovery"]);
  });

  test("settled change evidence lives in review and diagnostics, not as a second ordinary conclusion", () => {
    expect(coalesceTerminalRows([passedCommand, settledChange], "NORMAL").map((row) => row.id))
      .toEqual(["command_passed"]);
    expect(coalesceTerminalRows([passedCommand, settledChange], "SUMMARY").map((row) => row.id))
      .toEqual(["command_passed"]);
    expect(coalesceTerminalRows([passedCommand, settledChange], "DIAGNOSTICS").map((row) => row.id))
      .toEqual(["command_passed", "change_applied"]);
  });

  test("unknown owns its run without hiding evidence from earlier runs", () => {
    const previousVerification: TimelineRow = {
      ...base,
      runId: "run_0",
      id: "verification:run_0",
      kind: "verification",
      label: "Checks",
      status: "passed",
      summary: "20 tests passed",
      artifactRefs: [],
    };
    const failed: TimelineRow = {
      ...base,
      id: "run-failed:run_1",
      kind: "notice",
      tone: "warning",
      title: "Task paused",
      detail: "Tool outcome unknown",
    };
    const unknown: TimelineRow = {
      ...base,
      id: "unknown:run_1",
      kind: "unknown",
      title: "",
      explanation: "Outcome unknown",
      reasonCode: "tool.outcome-unknown",
      evidence: [],
      reconcileAvailable: false,
    };
    const recovery: TimelineRow = {
      ...base,
      runId: "",
      id: "recovery",
      kind: "recovery",
      title: "Continue",
      summary: "Preserved",
      status: "available",
      prepareAvailable: true,
    };

    expect(coalesceTerminalRows([previousVerification, failed, unknown, recovery], "NORMAL")
      .map((row) => row.id))
      .toEqual(["unknown:run_1"]);
  });

  test("ordinary conversation leaves verification in diagnostics", () => {
    const first: TimelineRow = {
      ...base,
      runId: "run_1",
      id: "verification:run_1",
      kind: "verification",
      label: "Checks",
      status: "unverified",
      summary: "No checks",
      artifactRefs: [],
    };
    const latest: TimelineRow = {
      ...base,
      runId: "run_2",
      id: "verification:run_2",
      kind: "verification",
      label: "Checks",
      status: "partial",
      summary: "Syntax checked",
      artifactRefs: [],
    };

    expect(coalesceTerminalRows([first, latest], "NORMAL").map((row) => row.id))
      .toEqual([]);
    expect(coalesceTerminalRows([first, latest], "DIAGNOSTICS").map((row) => row.id))
      .toEqual(["verification:run_1", "verification:run_2"]);
  });

  test("one run consolidates commentary and tool evidence without changing canonical row order", () => {
    const user: TimelineRow = {
      ...base,
      id: "user_1",
      kind: "user-prompt",
      text: "Fix the snake game",
    };
    const followUp: TimelineRow = {
      ...commentary,
      id: "assistant_commentary_2",
      markdown: "The failing direction transition is isolated; I am applying the focused fix.",
    };

    const grouped = groupRunProgress([
      user,
      commentary,
      exploration,
      failedCommand,
      followUp,
      passedCommand,
      finalAnswer,
    ]);

    expect(grouped).toHaveLength(3);
    expect(grouped[0]).toBe(user);
    expect(grouped[2]).toBe(finalAnswer);
    expect(grouped[1]).toMatchObject({
      kind: "run-progress",
      runId: "run_1",
      status: "complete",
      hasFailure: true,
    });
    if (grouped[1]?.kind !== "run-progress") throw new Error("expected run progress group");
    expect(grouped[1].rows.map((row) => row.id)).toEqual([
      "assistant_commentary",
      "work_1",
      "command_failed",
      "assistant_commentary_2",
      "command_passed",
    ]);
  });

  test("active run keeps its consolidated progress expanded state authoritative", () => {
    const activeExploration: TimelineRow = {
      ...exploration,
      status: "active",
      operations: [{
        id: "read_1",
        kind: "read",
        label: "Read src/game.ts",
        primaryPath: "src/game.ts",
        summary: "Reading",
        status: "active",
        smallFacts: [],
        artifactRefs: [],
      }],
    };
    const grouped = groupRunProgress([commentary, activeExploration], new Set(["run_1"]));

    expect(grouped).toHaveLength(1);
    expect(grouped[0]).toMatchObject({
      kind: "run-progress",
      status: "active",
      hasFailure: false,
    });
  });
});
