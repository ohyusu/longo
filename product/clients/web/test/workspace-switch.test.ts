import { describe, expect, it } from "vitest";
import type { WorkbenchPhase } from "@ohyusu/longo-app-client/projection";
import { canArchiveSession, canSwitchWorkspace, nextTaskSessionId } from "@/product/shell/workspace-switch";

describe("Desktop workspace switching", () => {
  it.each<WorkbenchPhase>([
    "idle",
    "answered",
    "completed",
    "partial",
    "unknown",
    "failed",
  ])("allows terminal or recoverable phase %s", (phase) => {
    expect(canSwitchWorkspace([{ phase }])).toBe(true);
  });

  it.each<WorkbenchPhase>([
    "running",
    "waiting-for-approval",
    "waiting-for-question",
    "cancelling",
  ])("blocks active phase %s", (phase) => {
    expect(canSwitchWorkspace([{ phase }])).toBe(false);
  });

  it("blocks project switching when another task is active", () => {
    expect(canSwitchWorkspace([
      { phase: "completed" },
      { phase: "running" },
      { phase: "answered" },
    ])).toBe(false);
  });

  it("retains a fresh managed-worktree owner until the first task submission", () => {
    expect(nextTaskSessionId("", "", "session-worktree", () => "session-random"))
      .toBe("session-worktree");
    expect(nextTaskSessionId("session-retained", "", "session-worktree", () => "session-random"))
      .toBe("session-retained");
    expect(nextTaskSessionId("", "session-selected", "session-worktree", () => "session-random"))
      .toBe("session-selected");
  });

  it("keeps settled task metadata independent from another active task", () => {
    expect(canArchiveSession("completed")).toBe(true);
    expect(canArchiveSession("waiting-for-question")).toBe(false);
  });
});
