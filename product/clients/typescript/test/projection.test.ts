import { describe, expect, test } from "bun:test";
import {
  createEmptyProjectionSnapshot,
  ProjectionStore,
  type AssistantMessageRow,
} from "../src/projection.js";

describe("ProjectionStore", () => {
  test("coalesces volatile assistant deltas into one live row", () => {
    const scheduled: Array<() => void> = [];
    const store = new ProjectionStore(createEmptyProjectionSnapshot(), {
      scheduleVolatileCommit: (commit) => scheduled.push(commit),
    });
    const identity = {
      id: "live-1",
      kind: "assistant" as const,
      phase: "commentary" as const,
      sessionId: "session-1",
      runId: "run-1",
      occurredAt: "2026-08-15T00:00:00Z",
      streaming: true,
    };

    store.appendAssistantDelta(identity, "正在");
    store.appendAssistantDelta(identity, "检查代码");

    expect(scheduled).toHaveLength(1);
    expect(store.getSnapshot().liveAssistant).toBeUndefined();
    scheduled[0]!();
    expect(store.getSnapshot().liveAssistant?.markdown).toBe("正在检查代码");
  });

  test("preserves unchanged projection identities during a volatile assistant commit", () => {
    const store = new ProjectionStore();
    const before = store.getSnapshot();

    store.appendAssistantDelta({
      id: "live-1",
      kind: "assistant",
      phase: "commentary",
      sessionId: "session-1",
      runId: "run-1",
      occurredAt: "2026-08-15T00:00:00Z",
      streaming: true,
    }, "正在检查代码");

    const after = store.getSnapshot();
    expect(after).not.toBe(before);
    expect(after.connection).toBe(before.connection);
    expect(after.sessions).toBe(before.sessions);
    expect(after.committedRows).toBe(before.committedRows);
    expect(after.runArtifacts).toBe(before.runArtifacts);
    expect(after.verification).toBe(before.verification);
    expect(after.gitDelivery).toBe(before.gitDelivery);
  });

  test("commits the live row as immutable history", () => {
    const store = new ProjectionStore();
    const committed: AssistantMessageRow = {
      id: "assistant-1",
      kind: "assistant",
      phase: "commentary",
      sessionId: "session-1",
      runId: "run-1",
      occurredAt: "2026-08-15T00:00:00Z",
      markdown: "完成",
      streaming: false,
    };

    store.commitLiveAssistant(committed);

    expect(store.getSnapshot().committedRows).toEqual([committed]);
    expect(store.getSnapshot().liveAssistant).toBeUndefined();
    expect(Object.isFrozen(store.getSnapshot().committedRows)).toBe(true);
  });

  test("freezes run-scoped terminal artifacts without inventing client authority", () => {
    const store = new ProjectionStore();
    store.applyAuthoritative((current) => ({
      ...current,
      runArtifacts: {
        runId: "run-1",
        artifacts: [{
          uri: `artifact://${"a".repeat(32)}`,
          label: "stdout 1",
          mediaType: "text/plain; charset=utf-8",
          stream: "stdout",
          toolCallId: "command-1",
        }],
      },
    }));

    expect(store.getSnapshot().runArtifacts.runId).toBe("run-1");
    expect(Object.isFrozen(store.getSnapshot().runArtifacts)).toBe(true);
    expect(Object.isFrozen(store.getSnapshot().runArtifacts.artifacts)).toBe(true);
  });

  test("rejects a backwards cursor inside one authority epoch", () => {
    const store = new ProjectionStore({
      ...createEmptyProjectionSnapshot(),
      connection: {
        status: "ready",
        epoch: "epoch-a",
        sequence: 8,
        detail: "connected",
      },
    });

    expect(() => store.replaceAuthoritative({
      ...store.getSnapshot(),
      connection: {
        status: "ready",
        epoch: "epoch-a",
        sequence: 7,
        detail: "stale",
      },
    })).toThrow("cursor moved backwards");
  });

  test("notifies React-style external store subscribers", () => {
    const store = new ProjectionStore();
    let calls = 0;
    const unsubscribe = store.subscribe(() => calls++);
    store.replaceAuthoritative({
      ...store.getSnapshot(),
      connection: {
        status: "ready",
        epoch: "epoch-a",
        sequence: 1,
        detail: "connected",
      },
    });
    unsubscribe();
    store.commitLiveAssistant({
      id: "assistant-1",
      kind: "assistant",
      phase: "final",
      sessionId: "session-1",
      runId: "run-1",
      occurredAt: "2026-08-15T00:00:00Z",
      markdown: "done",
      streaming: false,
    });
    expect(calls).toBe(1);
  });
});
