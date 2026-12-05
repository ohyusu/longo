import { describe, expect, test } from "vitest";
import type { VerificationView } from "@ohyusu/longo-app-client/projection";
import {
  taskCompletionCheckState,
  taskCompletionReadiness,
} from "@/product/review/task-completion-readiness";

const partialVerification: VerificationView = {
  status: "partial",
  summary: "one check failed",
  required: true,
  relation: "STALE",
  kind: "MAVEN",
  commandDigest: "a".repeat(64),
  workspaceDigest: "b".repeat(64),
  currentWorkspaceDigest: "c".repeat(64),
  scopeComplete: false,
  evidenceComplete: true,
  artifacts: [],
  attempts: [],
};

describe("task completion readiness", () => {
  test("preserves the Java-retained failed-check disposition across view changes", () => {
    expect(taskCompletionReadiness("changes-verification-failed", partialVerification))
      .toBe("blocked");
  });

  test("preserves the Java-retained missing-check disposition across view changes", () => {
    expect(taskCompletionReadiness("changes-need-verification", {
      ...partialVerification,
      status: "failed",
    })).toBe("needs-checks");
  });

  test("refines retained completion into user-facing check states without overriding authority", () => {
    expect(taskCompletionCheckState("changes-verification-failed", {
      ...partialVerification,
      status: "passed",
      relation: "CURRENT",
    })).toBe("failed");
    expect(taskCompletionCheckState("changes-need-verification", partialVerification))
      .toBe("stale");
    expect(taskCompletionCheckState("changes-ready", {
      ...partialVerification,
      status: "running",
      relation: "CURRENT",
    })).toBe("running");
    expect(taskCompletionCheckState("changes-ready", {
      ...partialVerification,
      status: "unverified",
      relation: "NONE",
    })).toBe("unverified");
    expect(taskCompletionCheckState("changes-ready", {
      ...partialVerification,
      status: "passed",
      relation: "CURRENT",
      scopeComplete: true,
      evidenceComplete: true,
    })).toBe("ready");
  });
});
