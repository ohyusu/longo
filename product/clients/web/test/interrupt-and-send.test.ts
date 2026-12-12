import { interruptAndSend, type InterruptAndSendSession } from "@/app/bootstrap/interrupt-and-send";
import { recoverySessionId } from "@/app/bootstrap/recovery-session-identity";
import { describe, expect, test, vi } from "vitest";

function harness(initial: Readonly<Record<string, InterruptAndSendSession>>) {
  const sessions = new Map(Object.entries(initial));
  const order: string[] = [];
  const startReplacement = vi.fn(async (sessionId: string, continuation: "NORMAL" | "RECOVERY") => {
    order.push(`start:${sessionId}:${continuation}`);
  });
  return {
    sessions,
    order,
    startReplacement,
    dependencies: {
      cancel: vi.fn(async (runId: string) => {
        order.push(`cancel:${runId}`);
        return { accepted: true, reason: "accepted" };
      }),
      waitForTerminal: vi.fn(async (runId: string) => {
        order.push(`terminal:${runId}`);
      }),
      refreshSessions: vi.fn(async () => {
        order.push("refresh");
      }),
      session: async (sessionId: string) => sessions.get(sessionId),
      recover: vi.fn(async (sourceSessionId: string, targetSessionId: string) => {
        order.push(`recover:${sourceSessionId}:${targetSessionId}`);
        sessions.set(targetSessionId, {
          continuation: "RECOVERY",
          forkedFromSessionId: sourceSessionId,
        });
      }),
      select: vi.fn(async (sessionId: string) => {
        order.push(`select:${sessionId}`);
      }),
    },
  };
}

describe("interruptAndSend", () => {
  test("uses the same retry-stable recovery identity as explicit continuation", async () => {
    const test = harness({
      task: { continuation: "RECOVERY_REQUIRED", forkedFromSessionId: "" },
    });

    const target = await interruptAndSend({
      runId: "run-active",
      sessionId: "task",
      dependencies: test.dependencies,
      startReplacement: test.startReplacement,
    });

    expect(target).toBe(recoverySessionId("task"));
    expect(test.dependencies.recover).toHaveBeenCalledWith("task", target);
  });

  test("stops, waits, prepares recovery, then starts the retained guidance", async () => {
    const test = harness({
      task: { continuation: "RECOVERY_REQUIRED", forkedFromSessionId: "" },
    });

    const target = await interruptAndSend({
      runId: "run-active",
      sessionId: "task",
      createSessionId: () => "task-recovery",
      dependencies: test.dependencies,
      startReplacement: test.startReplacement,
    });

    expect(target).toBe("task-recovery");
    expect(test.order).toEqual([
      "cancel:run-active",
      "terminal:run-active",
      "refresh",
      "recover:task:task-recovery",
      "refresh",
      "select:task-recovery",
      "start:task-recovery:RECOVERY",
    ]);
  });

  test("continues the same task when the old Run completed during cancellation", async () => {
    const test = harness({
      task: { continuation: "NORMAL", forkedFromSessionId: "" },
    });

    const target = await interruptAndSend({
      runId: "run-raced-to-completion",
      sessionId: "task",
      createSessionId: () => "unused",
      dependencies: test.dependencies,
      startReplacement: test.startReplacement,
    });

    expect(target).toBe("task");
    expect(test.dependencies.recover).not.toHaveBeenCalled();
    expect(test.startReplacement).toHaveBeenCalledWith("task", "NORMAL");
  });

  test("does not consume or start the replacement input when cancellation is rejected", async () => {
    const test = harness({
      task: { continuation: "NORMAL", forkedFromSessionId: "" },
    });
    test.dependencies.cancel.mockResolvedValueOnce({ accepted: false, reason: "already terminal" });

    await expect(interruptAndSend({
      runId: "run-stale",
      sessionId: "task",
      createSessionId: () => "unused",
      dependencies: test.dependencies,
      startReplacement: test.startReplacement,
    })).rejects.toThrow("already terminal");

    expect(test.dependencies.waitForTerminal).not.toHaveBeenCalled();
    expect(test.startReplacement).not.toHaveBeenCalled();
  });

  test("refuses a recovery package that is not bound to the stopped task", async () => {
    const test = harness({
      task: { continuation: "RECOVERY_REQUIRED", forkedFromSessionId: "" },
    });
    test.dependencies.recover.mockImplementationOnce(async (_source, target) => {
      test.sessions.set(target, {
        continuation: "RECOVERY",
        forkedFromSessionId: "another-task",
      });
    });

    await expect(interruptAndSend({
      runId: "run-active",
      sessionId: "task",
      createSessionId: () => "bad-recovery",
      dependencies: test.dependencies,
      startReplacement: test.startReplacement,
    })).rejects.toThrow("could not prepare a safe continuation");
    expect(test.startReplacement).not.toHaveBeenCalled();
  });

  test("resolves the original RECOVERY input instead of treating lineage as its receipt", async () => {
    const test = harness({
      task: { continuation: "RECOVERY_REQUIRED", forkedFromSessionId: "" },
      "task-recovery": { continuation: "NORMAL", forkedFromSessionId: "task" },
    });

    const target = await interruptAndSend({
      runId: "run-active",
      sessionId: "task",
      createSessionId: () => "task-recovery",
      dependencies: test.dependencies,
      startReplacement: test.startReplacement,
    });

    expect(target).toBe("task-recovery");
    expect(test.dependencies.recover).not.toHaveBeenCalled();
    expect(test.dependencies.select).toHaveBeenCalledWith("task-recovery");
    expect(test.startReplacement).toHaveBeenCalledWith("task-recovery", "RECOVERY");
  });
});
