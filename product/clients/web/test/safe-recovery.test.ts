import { createHash } from "node:crypto";
import {
  safelyResumeInterruptedTask,
  type SafeRecoverySession,
} from "@/app/bootstrap/safe-recovery";
import { recoverySessionId } from "@/app/bootstrap/recovery-session-identity";
import { describe, expect, test, vi } from "vitest";

function harness(source: SafeRecoverySession = {
  continuation: "RECOVERY_REQUIRED",
  forkedFromSessionId: "",
}) {
  const sessions = new Map<string, SafeRecoverySession>([["task", source]]);
  const order: string[] = [];
  return {
    sessions,
    order,
    dependencies: {
      recover: vi.fn(async (sourceSessionId: string, targetSessionId: string) => {
        order.push(`recover:${sourceSessionId}:${targetSessionId}`);
        sessions.set(targetSessionId, {
          continuation: "RECOVERY",
          forkedFromSessionId: sourceSessionId,
        });
      }),
      refreshSessions: vi.fn(async () => { order.push("refresh"); }),
      session: async (sessionId: string) => sessions.get(sessionId),
      select: vi.fn(async (sessionId: string) => { order.push(`select:${sessionId}`); }),
      start: vi.fn(async (sessionId: string) => { order.push(`start:${sessionId}`); }),
    },
  };
}

describe("safelyResumeInterruptedTask", () => {
  test("uses the retry-stable recovery identity by default", async () => {
    const test = harness();
    const target = await safelyResumeInterruptedTask({
      sourceSessionId: "task",
      dependencies: test.dependencies,
    });

    expect(target).toBe(recoverySessionId("task"));
    expect(test.dependencies.recover).toHaveBeenCalledWith("task", target);
  });

  test("prepares, verifies, selects, and only then starts recovery", async () => {
    const test = harness();

    const target = await safelyResumeInterruptedTask({
      sourceSessionId: "task",
      createSessionId: () => "task-recovery",
      dependencies: test.dependencies,
    });

    expect(target).toBe("task-recovery");
    expect(test.order).toEqual([
      "recover:task:task-recovery",
      "refresh",
      "select:task-recovery",
      "start:task-recovery",
    ]);
  });

  test("does not create another branch after the source boundary changed", async () => {
    const test = harness({ continuation: "NORMAL", forkedFromSessionId: "" });

    await expect(safelyResumeInterruptedTask({
      sourceSessionId: "task",
      createSessionId: () => "unused",
      dependencies: test.dependencies,
    })).rejects.toThrow("no longer requires recovery");
    expect(test.dependencies.recover).not.toHaveBeenCalled();
  });

  test("never consumes a recovery branch with the wrong lineage", async () => {
    const test = harness();
    test.dependencies.recover.mockImplementationOnce(async (_source, target) => {
      test.sessions.set(target, {
        continuation: "RECOVERY",
        forkedFromSessionId: "another-task",
      });
    });

    await expect(safelyResumeInterruptedTask({
      sourceSessionId: "task",
      createSessionId: () => "bad-recovery",
      dependencies: test.dependencies,
    })).rejects.toThrow("not published with a consumable");
    expect(test.dependencies.start).not.toHaveBeenCalled();
  });

  test("replays the same recovery target after a committed response is lost", async () => {
    const test = harness();
    const target = recoverySessionId("task");
    test.dependencies.recover.mockImplementationOnce(async (source, targetSessionId) => {
      test.sessions.set(targetSessionId, {
        continuation: "RECOVERY",
        forkedFromSessionId: source,
      });
      throw new Error("response lost after commit");
    });

    await expect(safelyResumeInterruptedTask({
      sourceSessionId: "task",
      createSessionId: () => recoverySessionId("task"),
      dependencies: test.dependencies,
    })).rejects.toThrow("response lost after commit");
    // The active task directory publishes only the recovery leaf after the
    // committed response loss; the source remains available through lineage.
    test.sessions.delete("task");

    const replayed = await safelyResumeInterruptedTask({
      sourceSessionId: "task",
      createSessionId: () => recoverySessionId("task"),
      dependencies: test.dependencies,
    });

    expect(replayed).toBe(target);
    expect(test.dependencies.recover).toHaveBeenNthCalledWith(1, "task", target);
    expect(test.dependencies.recover).toHaveBeenCalledTimes(1);
    expect([...test.sessions.keys()].filter((sessionId) => sessionId !== "task"))
      .toEqual([target]);
    expect(test.dependencies.start).toHaveBeenCalledWith(target);
  });

  test("resolves the original input receipt even after the recovery boundary was consumed", async () => {
    const target = recoverySessionId("task");
    const test = harness();
    test.sessions.delete("task");
    test.sessions.set(target, {
      continuation: "NORMAL",
      forkedFromSessionId: "task",
    });

    const selected = await safelyResumeInterruptedTask({
      sourceSessionId: "task",
      createSessionId: () => target,
      dependencies: test.dependencies,
    });

    expect(selected).toBe(target);
    expect(test.dependencies.recover).not.toHaveBeenCalled();
    expect(test.dependencies.select).toHaveBeenCalledWith(target);
    expect(test.dependencies.start).toHaveBeenCalledWith(target);
  });

  test("rejects an occupied stable recovery identity with different lineage", async () => {
    const target = recoverySessionId("task");
    const test = harness();
    test.sessions.set(target, {
      continuation: "NORMAL",
      forkedFromSessionId: "another-task",
    });

    await expect(safelyResumeInterruptedTask({
      sourceSessionId: "task",
      createSessionId: () => target,
      dependencies: test.dependencies,
    })).rejects.toThrow("different lineage");
    expect(test.dependencies.recover).not.toHaveBeenCalled();
    expect(test.dependencies.select).not.toHaveBeenCalled();
  });

  test("keeps exact UTF-16 source identities independent during recovery", async () => {
    const fixture = harness();
    fixture.sessions.delete("task");
    const sources = ["task-\uD800", "task-\uD801", "task-\uDC00", "task-\uFFFD"];
    for (const source of sources) {
      fixture.sessions.set(source, { continuation: "RECOVERY_REQUIRED", forkedFromSessionId: "" });
    }
    const targets: string[] = [];
    for (const source of sources) {
      const target = await safelyResumeInterruptedTask({
        sourceSessionId: source,
        dependencies: fixture.dependencies,
      });
      targets.push(target);
      expect(fixture.sessions.get(target)?.forkedFromSessionId).toBe(source);
      expect(fixture.dependencies.start).toHaveBeenLastCalledWith(target);
    }
    expect(new Set(targets).size).toBe(sources.length);
    expect(fixture.dependencies.recover).toHaveBeenCalledTimes(sources.length);
  });

  test("reuses an exact UTF-16 recovery target after a committed response is lost", async () => {
    const fixture = harness();
    const source = "task-\uD800";
    fixture.sessions.delete("task");
    fixture.sessions.set(source, { continuation: "RECOVERY_REQUIRED", forkedFromSessionId: "" });
    fixture.dependencies.recover.mockImplementationOnce(async (original, target) => {
      fixture.sessions.set(target, { continuation: "RECOVERY", forkedFromSessionId: original });
      throw new Error("response lost after commit");
    });

    await expect(safelyResumeInterruptedTask({
      sourceSessionId: source,
      dependencies: fixture.dependencies,
    })).rejects.toThrow("response lost after commit");
    const target = fixture.dependencies.recover.mock.calls[0]?.[1];
    expect(target).toBeDefined();
    fixture.sessions.delete(source);
    expect(await safelyResumeInterruptedTask({
      sourceSessionId: source,
      dependencies: fixture.dependencies,
    })).toBe(target);
    expect(fixture.dependencies.recover).toHaveBeenCalledTimes(1);
    expect(fixture.dependencies.start).toHaveBeenCalledWith(target);
    expect([...fixture.sessions.keys()]).toEqual([target]);
  });

  test("preserves the existing recovery digest for scalar source text", () => {
    for (const source of ["task", "task-\u{1F600}", "x".repeat(160)]) {
      const digest = createHash("sha256").update("compileflow.recovery-session/v1\0" + source).digest("hex");
      expect(recoverySessionId(source)).toBe("session_recovery_" + digest);
    }
  });

  test("binds different source boundaries to different bounded recovery identities", () => {
    const first = recoverySessionId("task-a");
    expect(first).toBe(recoverySessionId("task-a"));
    expect(first).not.toBe(recoverySessionId("task-b"));
    expect(first).toMatch(/^session_recovery_[0-9a-f]{64}$/u);
    expect(first.length).toBeLessThanOrEqual(160);
  });
});
