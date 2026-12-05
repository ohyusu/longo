import type { ProjectionSnapshot } from "@ohyusu/longo-app-client/projection";
import { describe, expect, it } from "vitest";
import {
  captureNativeAttention,
  nativeAttentionBadgeCount,
  nativeAttentionEvent,
} from "@/product/notifications/native-attention";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";

describe("native attention projection", () => {
  it("does not notify for restored state but detects a newly issued approval", () => {
    const fixture = createWorkbenchFixture();
    const restored = captureNativeAttention(fixture);
    expect(nativeAttentionEvent(restored, restored)).toBeUndefined();

    const second = {
      ...fixture.pendingApprovals[0]!,
      id: "approval-2",
      approvalId: "approval-2",
      toolCallId: "call-approval-2",
    };
    const current = captureNativeAttention({
      ...fixture,
      pendingApprovals: [...fixture.pendingApprovals, second],
    });
    expect(nativeAttentionEvent(restored, current)).toEqual({
      kind: "approval",
      count: 1,
      sessionId: "session-current",
    });
  });

  it("targets one exact task but keeps aggregate notifications navigation-neutral", () => {
    const fixture = createWorkbenchFixture();
    const before = captureNativeAttention({ ...fixture, pendingApprovals: [] });
    const sameSession = captureNativeAttention({
      ...fixture,
      pendingApprovals: [
        fixture.pendingApprovals[0]!,
        { ...fixture.pendingApprovals[0]!, approvalId: "approval-same-task" },
      ],
    });
    expect(nativeAttentionEvent(before, sameSession)).toEqual({
      kind: "approval",
      count: 2,
      sessionId: "session-current",
    });

    const differentSessions = captureNativeAttention({
      ...fixture,
      pendingApprovals: [
        fixture.pendingApprovals[0]!,
        { ...fixture.pendingApprovals[0]!, approvalId: "approval-other-task", sessionId: "session-previous" },
      ],
    });
    expect(nativeAttentionEvent(before, differentSessions)).toEqual({
      kind: "approval",
      count: 2,
    });
  });

  it("prioritizes unknown and failure transitions over ordinary completion", () => {
    const fixture = createWorkbenchFixture();
    const before = captureNativeAttention(withPhases(fixture, ["running", "running", "running"]));
    const after = captureNativeAttention(withPhases(fixture, ["completed", "failed", "unknown"]));
    expect(nativeAttentionEvent(before, after)).toEqual({
      kind: "unknown",
      count: 1,
      sessionId: fixture.sessions[2]!.id,
    });
  });

  it("notifies when a background task begins waiting for approval or an answer", () => {
    const fixture = createWorkbenchFixture();
    const before = captureNativeAttention(withPhases(fixture, ["running", "running", "running"]));
    const approval = captureNativeAttention(withPhases(fixture, [
      "running", "waiting-for-approval", "running",
    ]));
    expect(nativeAttentionEvent(before, approval)).toEqual({
      kind: "approval",
      count: 1,
      sessionId: fixture.sessions[1]!.id,
    });

    const question = captureNativeAttention(withPhases(fixture, [
      "running", "running", "waiting-for-question",
    ]));
    expect(nativeAttentionEvent(before, question)).toEqual({
      kind: "question",
      count: 1,
      sessionId: fixture.sessions[2]!.id,
    });
  });

  it("badges actionable identities without counting historical completion", () => {
    const fixture = createWorkbenchFixture();
    expect(nativeAttentionBadgeCount(fixture)).toBe(2);
    expect(nativeAttentionBadgeCount({
      ...fixture,
      pendingApprovals: [],
      sessions: fixture.sessions.map((session) => ({
        ...session,
        phase: "completed" as const,
        continuation: "NORMAL" as const,
      })),
    })).toBe(0);
  });
});

function withPhases(
  fixture: ProjectionSnapshot,
  phases: readonly ProjectionSnapshot["sessions"][number]["phase"][],
): ProjectionSnapshot {
  return {
    ...fixture,
    pendingApprovals: [],
    sessions: fixture.sessions.map((session, index) => ({
      ...session,
      phase: phases[index] ?? session.phase,
      continuation: "NORMAL" as const,
    })),
  };
}
