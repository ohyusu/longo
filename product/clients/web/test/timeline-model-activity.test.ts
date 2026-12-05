import { describe, expect, test } from "vitest";
import { activeRunStatusCopyKey } from "@/product/task/active-run-presentation";
import { timelineItems } from "@/product/timeline/timeline-view";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";

describe("Timeline model activity", () => {
  test("uses one authoritative activity interpretation across live surfaces", () => {
    expect(activeRunStatusCopyKey({ phase: "running" })).toBe("context.running");
    for (const [phase, copyKey] of [
      ["waiting", "context.running.waitingModel"],
      ["reasoning", "context.running.reasoning"],
      ["finalizing", "context.running.finalizing"],
    ] as const) {
      expect(activeRunStatusCopyKey({
        phase: "running",
        modelActivity: { runId: "run-1", phase, startedAt: "", lastProgressAt: "" },
      })).toBe(copyKey);
    }
    expect(activeRunStatusCopyKey({
      phase: "running",
      modelActivity: {
        runId: "run-1", phase: "retrying", retryPhase: "backoff", retryReason: "rate-limit",
        startedAt: "", lastProgressAt: "",
      },
    })).toBe("context.running.rateLimited");
    expect(activeRunStatusCopyKey({
      phase: "running",
      modelActivity: {
        runId: "run-1", phase: "retrying", retryPhase: "backoff", retryReason: "unavailable",
        startedAt: "", lastProgressAt: "",
      },
    })).toBe("context.running.retryBackoff");
    expect(activeRunStatusCopyKey({
      phase: "running",
      modelActivity: {
        runId: "run-1", phase: "retrying", retryPhase: "attempt",
        startedAt: "", lastProgressAt: "",
      },
    })).toBe("context.running.retryAttempt");
    expect(activeRunStatusCopyKey({
      phase: "cancelling",
      modelActivity: {
        runId: "run-1", phase: "reasoning", startedAt: "", lastProgressAt: "",
      },
    })).toBe("session.phase.cancelling");
  });

  test("leaves model waiting to the contextual rail instead of duplicating it in the timeline", () => {
    const fixture = createWorkbenchFixture();
    const projection = {
      ...fixture,
      phase: "running" as const,
      pendingApprovals: [],
      pendingQuestions: [],
      committedRows: [{
        id: "prompt",
        kind: "user-prompt" as const,
        sessionId: fixture.selectedSessionId,
        runId: "run-slow",
        occurredAt: "2026-08-29T10:00:00Z",
        text: "实现军旗游戏",
      }],
      modelActivity: {
        runId: "run-slow",
        phase: "reasoning" as const,
        startedAt: "invalid-provider-time",
        lastProgressAt: "2026-08-29T10:00:30Z",
      },
    };

    expect(timelineItems(projection, "NORMAL")).toEqual([
      projection.committedRows[0],
    ]);
  });
});
