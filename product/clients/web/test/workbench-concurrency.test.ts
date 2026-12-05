import {
  backgroundTaskSubmissionBlocked,
  preferredReviewTab,
} from "@/product/shell/workbench-projection";
import { createWorkbenchFixture } from "@/projection/fixtures/workbench-fixture";
import { describe, expect, test } from "vitest";

type Task = Parameters<typeof backgroundTaskSubmissionBlocked>[0][number];

function task(
  id: string,
  phase: Task["phase"],
  executionEnvironment: Task["executionEnvironment"],
): Task {
  return { id, phase, executionEnvironment };
}

describe("Workbench task concurrency", () => {
  test("keeps a single-Run Host exclusive", () => {
    expect(backgroundTaskSubmissionBlocked(
      [task("background", "running", "worktree")],
      "new-task",
      "worktree",
      1,
    )).toBe(true);
  });

  test("admits a distinct worktree inside the Java-advertised Run bound", () => {
    expect(backgroundTaskSubmissionBlocked(
      [task("background", "running", "local")],
      "new-task",
      "worktree",
      2,
    )).toBe(false);
  });

  test("does not admit two tasks against the same local checkout", () => {
    expect(backgroundTaskSubmissionBlocked(
      [task("background", "running", "local")],
      "new-task",
      "local",
      2,
    )).toBe(true);
  });

  test("allows a local task beside isolated worktrees", () => {
    expect(backgroundTaskSubmissionBlocked(
      [task("background", "running", "worktree")],
      "new-task",
      "local",
      2,
    )).toBe(false);
  });

  test("keeps steering available for the selected Run even when every slot is occupied", () => {
    expect(backgroundTaskSubmissionBlocked(
      [
        task("selected", "waiting-for-approval", "worktree"),
        task("background", "running", "worktree"),
      ],
      "selected",
      "worktree",
      2,
    )).toBe(false);
  });
});

describe("Workbench Review entry", () => {
  test("opens recorded no-change checks even when they were insufficient", () => {
    const fixture = createWorkbenchFixture();
    expect(preferredReviewTab({
      ...fixture,
      changes: [],
      committedRows: fixture.committedRows.filter((row) => row.kind !== "change"),
      sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
        ? { ...session, taskOutcome: "answered" as const }
        : session),
      verification: {
        ...fixture.verification,
        status: "unverified",
        required: false,
        relation: "NONE",
        attempts: [{
          toolCallId: "partial-check",
          command: "./mvnw test -Dtest=OnlyOneTest",
          commandTruncated: false,
          outcome: "not-accepted",
          exitCode: 0,
          durationMillis: 850,
          kind: "MAVEN",
          commandDigest: "e".repeat(64),
          reasonCode: "VALIDATION_PARTIAL_TEST_SELECTION",
          authoritativeExplanation: "Partial test selection",
          artifacts: [],
        }],
      },
    })).toBe("verification");
  });

  test("keeps a no-change task with no check occurrence in details", () => {
    const fixture = createWorkbenchFixture();
    expect(preferredReviewTab({
      ...fixture,
      changes: [],
      committedRows: fixture.committedRows.filter((row) => row.kind !== "change"),
      sessions: fixture.sessions.map((session) => session.id === fixture.selectedSessionId
        ? { ...session, taskOutcome: "answered" as const }
        : session),
      verification: {
        ...fixture.verification,
        status: "unverified",
        required: false,
        relation: "NONE",
        attempts: [],
      },
    })).toBe("evidence");
  });
});
